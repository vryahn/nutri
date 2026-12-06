-- Run in one session on a disposable database with migrations 023, 027 and 030.
begin;
insert into auth.users (id) values
  ('03000000-0000-4000-8000-000000000001'),
  ('03000000-0000-4000-8000-000000000002');
set local role authenticated;
select set_config('request.jwt.claim.sub', '03000000-0000-4000-8000-000000000001', true);

do $$
declare
  v_food uuid;
  v_other_food uuid;
  v_recipe uuid;
  v_snapshot jsonb;
  v_items jsonb;
  v_start date := '2099-05-01';
  v_moved date := '2099-05-08';
  v_day date := '2099-05-02';
  v_payload jsonb;
  v_expected jsonb;
  v_original jsonb;
  v_override jsonb;
  v_undo text;
  v_creation uuid := gen_random_uuid();
  v_staged uuid := gen_random_uuid();
  v_staged_foods jsonb;
begin
  if has_function_privilege('anon', 'nutri.recipe_edit_snapshot(uuid)', 'EXECUTE')
     or has_function_privilege('anon', 'nutri.target_edit_rows()', 'EXECUTE')
     or has_function_privilege('anon', 'nutri.save_target_phase_checked(date,date,jsonb,jsonb)', 'EXECUTE')
     or has_function_privilege('anon', 'nutri.save_recipe_checked(uuid,text,numeric,jsonb,text,jsonb,text,jsonb,uuid)', 'EXECUTE') then
    raise exception 'Anonymous role can execute private RPC';
  end if;
  insert into nutri.foods (name, kcal) values ('Fixture A', 100) returning id into v_food;
  insert into nutri.foods (name, kcal) values ('Fixture B', 100) returning id into v_other_food;
  v_items := jsonb_build_array(jsonb_build_object('food_id', v_food, 'grams', 100),
    jsonb_build_object('food_id', v_other_food, 'grams', 100));
  v_recipe := nutri.save_recipe_checked(null, 'Fixture recipe', 160, '[{"name":"Half","grams":80}]', 'manual', v_items, null);
  if (select kcal from nutri.recipe_per_100g where recipe_id = v_recipe) <> 125 then
    raise exception 'R-01 recipe or cooked weight has incorrect totals';
  end if;
  v_staged_foods := jsonb_build_array(jsonb_build_object('id', v_staged, 'name', 'Staged ingredient',
    'kcal', 100, 'protein_g', 1, 'carbs_g', 12, 'fat_g', 1));
  begin
    perform nutri.save_recipe_checked(null, 'Atomic creation', -1, '[]', 'manual',
      jsonb_build_array(jsonb_build_object('food_id', v_staged, 'grams', 50)),
      null, v_staged_foods, v_creation);
    raise exception 'Recipe with invalid cooked weight saved';
  exception when invalid_parameter_value then null; end;
  if exists(select 1 from nutri.recipes where id = v_creation)
     or exists(select 1 from nutri.foods where id = v_staged) then
    raise exception 'R-05 partially created recipe or staged ingredient';
  end if;
  if nutri.save_recipe_checked(null, 'Atomic creation', 25, '[]', 'manual',
      jsonb_build_array(jsonb_build_object('food_id', v_staged, 'grams', 50)),
      null, v_staged_foods, v_creation) <> v_creation
     or nutri.save_recipe_checked(null, 'Atomic creation', 25, '[]', 'manual',
      jsonb_build_array(jsonb_build_object('food_id', v_staged, 'grams', 50)),
      null, v_staged_foods, v_creation) <> v_creation then
    raise exception 'R-05 retry after lost response duplicated recipe';
  end if;

  begin
    perform nutri.save_recipe_checked(null, 'Atomic creation', 25, '[]', 'manual',
      jsonb_build_array(jsonb_build_object('food_id', v_staged, 'grams', 50)),
      null, jsonb_set(v_staged_foods, '{0,kcal}', '200'), v_creation);
    raise exception 'R-05 different staged values treated as the same creation retry';
  exception when sqlstate 'PT409' then null; end;

  v_snapshot := nutri.recipe_edit_snapshot(v_recipe);
  -- A write from a previously released client changes the recipe after opening.
  perform nutri.save_recipe_atomic(v_recipe, 'Fixture recipe', 160, v_snapshot->'recipe'->'portions', 'manual',
    jsonb_set(v_items, '{0,grams}', '175'));
  begin
    perform nutri.save_recipe_checked(v_recipe, 'Stale edit', 150, '[]', 'manual', v_items, v_snapshot->>'revision');
    raise exception 'R-05 stale ingredient write accepted';
  exception when sqlstate 'PT409' then null; end;
  if (select grams from nutri.recipe_items where recipe_id = v_recipe and food_id = v_food) <> 175 then
    raise exception 'R-05 concurrent quantity changed';
  end if;
  v_snapshot := nutri.recipe_edit_snapshot(v_recipe);
  v_undo := nutri.delete_recipe_with_snapshot(v_recipe)->>'undo';
  begin
    perform nutri.restore_recipe(jsonb_set(v_snapshot, '{items,0,grams}', '-5')::text);
    raise exception 'Unsafe restore accepted';
  exception when check_violation then null; end;
  if exists(select 1 from nutri.recipes where id = v_recipe) then raise exception 'Partial recipe restored'; end if;
  perform nutri.restore_recipe(v_undo);
  if nutri.recipe_edit_snapshot(v_recipe) is distinct from v_snapshot then raise exception 'X-01 restored recipe differs'; end if;

  select jsonb_agg(jsonb_build_object('owner', auth.uid(), 'dow', dow, 'valid_from', v_start, 'kcal', 2000))
    into v_payload from generate_series(0, 6) dow;
  perform nutri.save_target_phase_checked(null, v_start, v_payload, '[]');
  select jsonb_agg(t->'_revision') into v_expected from jsonb_array_elements(nutri.target_edit_rows()) t where t->>'valid_from' = v_start::text;
  v_original := nutri.target_edit_rows();
  begin
    perform nutri.save_target_phase_checked(v_start, v_start, jsonb_set(v_payload, '{3,protein_g}', '-100'), v_expected);
    raise exception 'Negative phase value accepted';
  exception when invalid_parameter_value then null; end;
  if nutri.target_edit_rows() is distinct from v_original then raise exception 'Partial phase saved'; end if;
  update nutri.targets set kcal = 2175 where valid_from = v_start and dow = 0;
  begin
    perform nutri.save_target_phase_checked(v_start, v_start, v_payload, v_expected);
    raise exception 'O-03 stale phase edit accepted';
  exception when sqlstate 'PT409' then null; end;
  begin
    perform nutri.save_targets_wizard(v_start, v_payload, '[]', v_expected, true);
    raise exception 'O-03 stale wizard accepted';
  exception when sqlstate 'PT409' then null; end;
  select jsonb_agg(t->'_revision') into v_expected from jsonb_array_elements(nutri.target_edit_rows()) t where t->>'valid_from' = v_start::text;
  insert into nutri.targets (valid_from, dow, kcal) values (v_moved, 5, 2450);
  v_original := nutri.target_edit_rows();
  begin
    perform nutri.save_target_phase_checked(v_start, v_moved, (select jsonb_agg(row || jsonb_build_object('valid_from', v_moved)) from jsonb_array_elements(v_payload) row), v_expected);
    raise exception 'Move to an occupied phase date accepted';
  exception when unique_violation then null; end;
  if nutri.target_edit_rows() is distinct from v_original then raise exception 'Phase move partially applied'; end if;
  begin
    perform nutri.save_targets_wizard(v_start, v_payload,
      jsonb_build_array(jsonb_build_object('owner', auth.uid(), 'day', v_day)), v_expected, true);
    raise exception 'Empty wizard override accepted';
  exception when sqlstate 'PT422' then null; end;
  if nutri.target_edit_rows() is distinct from v_original then raise exception 'Wizard partly applied after empty override'; end if;
  begin
    perform nutri.save_target_override_checked(jsonb_build_object('day', v_day, 'label', 'Empty'), null);
    raise exception 'Empty override accepted';
  exception when sqlstate 'PT422' then null; end;
  begin
    insert into nutri.targets (day, kcal) values (v_day, -100);
    raise exception 'Negative override accepted on legacy REST route';
  exception when invalid_parameter_value then null; end;
  perform nutri.save_target_override_checked(jsonb_build_object('day', v_day, 'bounds', '{"sodio_mg":{"max":2300}}'::jsonb), null);
  select t into strict v_override from jsonb_array_elements(nutri.target_edit_rows()) t where t->>'day' = v_day::text;
  update nutri.targets set label = 'Concurrent' where day = v_day;
  begin
    perform nutri.save_target_override_checked(jsonb_build_object('day', v_day, 'kcal', 1234), v_override);
    raise exception 'Stale override accepted';
  exception when sqlstate 'PT409' then null; end;
  if (select label from nutri.targets where day = v_day) <> 'Concurrent' then raise exception 'Stale override corrupted label'; end if;

  update nutri.targets set kcal = 2300.333333333333333333 where day = v_day;
  select t into strict v_override from jsonb_array_elements(nutri.target_edit_rows()) t where t->>'day' = v_day::text;
  v_undo := nutri.delete_target_override((v_override->>'id')::uuid);
  perform nutri.restore_target_override(v_undo);
  if (select t from jsonb_array_elements(nutri.target_edit_rows()) t where t->>'day' = v_day::text) is distinct from v_override then
    raise exception 'X-01 restored override differs';
  end if;

  perform set_config('request.jwt.claim.sub', '03000000-0000-4000-8000-000000000002', true);
  if nutri.recipe_edit_snapshot(v_recipe) is not null or nutri.target_edit_rows() <> '[]' then
    raise exception 'Revision RPC leaked data to another owner';
  end if;
  begin
    perform nutri.restore_recipe(v_snapshot::text);
    raise exception 'Cross-owner restore accepted';
  exception when insufficient_privilege then null; end;
end;
$$;

rollback;
