-- Run on a disposable database with migrations 031–033. Both users and writes roll back.
begin;
insert into auth.users (id) values
  ('03300000-0000-4000-8000-000000000001'),
  ('03300000-0000-4000-8000-000000000002');
alter table nutri.targets disable trigger validate_target_write;
insert into nutri.targets (owner, day) values ('03300000-0000-4000-8000-000000000001', '2099-05-04');
alter table nutri.targets enable trigger validate_target_write;
set local role authenticated;
select set_config('request.jwt.claim.sub', '03300000-0000-4000-8000-000000000001', true);

do $$
declare
  v_owner uuid := auth.uid();
  v_other uuid := '03300000-0000-4000-8000-000000000002';
  v_food uuid;
  v_other_food uuid;
  v_measurement uuid;
  v_day date := '2099-05-03';
  v_phase date := '2099-05-01';
  v_id uuid;
  v_payload jsonb;
  v_result jsonb;
  v_original jsonb;
begin
  if has_function_privilege('anon', 'nutri.mcp_write(text,jsonb,uuid)', 'execute') then
    raise exception 'Anonymous role can execute MCP write';
  end if;

  insert into nutri.body_metrics (day, metrics, note, photo_paths)
    values (v_day, '{"cuello_cm":31}', 'QA', '["photo.webp"]') returning id into v_measurement;
  v_id := gen_random_uuid();
  v_original := nutri.mcp_write('log_measurement', '{"day":"2099-05-03","metrics":{"peso_kg":70}}', v_id);
  perform nutri.mcp_write('log_measurement', '{"day":"2099-05-03","metrics":{"cintura_cm":80}}');
  perform nutri.mcp_write('log_measurement', '{"day":"2099-05-03","metrics":{"peso_kg":70}}');
  begin
    perform nutri.mcp_write('log_measurement', '{"day":"2099-05-03","metrics":{"peso_kg":71}}');
    raise exception 'An unconfirmed measurement correction was accepted';
  exception when sqlstate 'PT409' then null;
  end;
  v_result := nutri.mcp_write('log_measurement',
    '{"day":"2099-05-03","metrics":{"peso_kg":71},"expected_metrics":{"peso_kg":70}}');
  begin
    perform nutri.mcp_write('log_measurement',
      '{"day":"2099-05-03","metrics":{"peso_kg":72},"expected_metrics":{"peso_kg":70}}');
    raise exception 'A stale measurement correction was accepted';
  exception when sqlstate 'PT409' then null;
  end;
  if v_result->'metrics' is distinct from '{"peso_kg":71,"cintura_cm":80,"cuello_cm":31}'::jsonb
     or (v_result->>'id')::uuid is distinct from v_measurement
     or not exists (select 1 from nutri.body_metrics
       where id = v_measurement and note = 'QA' and photo_paths = '["photo.webp"]') then
    raise exception 'Measurement lost data or blocked an accepted correction';
  end if;
  if nutri.mcp_write('log_measurement', '{"day":"2099-05-03","metrics":{"peso_kg":70}}', v_id) is distinct from v_original
     or (select metrics->>'peso_kg' from nutri.body_metrics where id = v_measurement) is distinct from '71' then
    raise exception 'Measurement retry overwrote a subsequent correction';
  end if;

  insert into nutri.targets (dow, valid_from, bounds)
    select d, v_phase, jsonb_build_object('kcal', jsonb_build_object('max', 1800 + 100 * d))
    from generate_series(0, 6) d;
  v_id := gen_random_uuid();
  v_payload := '{"day":"2099-05-04","bounds":{"protein_g":{"min":120}}}';
  v_original := nutri.mcp_write('set_target_bounds', v_payload, v_id);
  if v_original->>'scope' is distinct from 'phase' or v_original->>'rows' is distinct from '7'
     or (select count(*) from nutri.targets where valid_from = v_phase and (bounds->'kcal'->>'max')::integer = 1800 + 100 * dow
         and bounds->'protein_g' = '{"min":120}') <> 7
     or (select bounds from nutri.targets where day = '2099-05-04') is distinct from '{}'::jsonb then
    raise exception 'Phase patch discarded weekday values or selected an empty legacy override';
  end if;
  perform nutri.mcp_write('set_target_bounds', '{"day":"2099-05-04","bounds":{"protein_g":{"min":130}}}');
  if nutri.mcp_write('set_target_bounds', v_payload, v_id) is distinct from v_original
     or (select count(*) from nutri.targets where valid_from = v_phase and bounds->'protein_g' = '{"min":130}') <> 7 then
    raise exception 'Target retry overwrote a later change';
  end if;

  insert into nutri.targets (day, bounds) values (v_day, '{"kcal":{"max":2250},"fat_g":{"max":90}}');
  v_result := nutri.mcp_write('set_target_bounds', '{"day":"2099-05-03","bounds":{"kcal":null}}');
  if v_result->>'scope' is distinct from 'override' or v_result->'bounds' is distinct from '{"fat_g":{"max":90}}'::jsonb then
    raise exception 'Override patch changed an unrelated bound';
  end if;
  begin
    perform nutri.mcp_write('set_target_bounds', '{"day":"2099-05-03","bounds":{"fat_g":null}}');
    raise exception 'An empty override was saved';
  exception when sqlstate 'PT422' then null;
  end;

  insert into nutri.foods (name, kcal, carbs_g) values ('MCP fixture', 100, 25) returning id into v_food;
  perform set_config('request.jwt.claim.sub', v_other::text, true);
  insert into nutri.foods (name, kcal) values ('Foreign MCP fixture', 200) returning id into v_other_food;
  perform set_config('request.jwt.claim.sub', v_owner::text, true);
  v_payload := jsonb_build_object('name', 'MCP recipe', 'cooked_weight_g', 80, 'portions', '[]'::jsonb,
    'items', jsonb_build_array(jsonb_build_object('food_id', v_other_food, 'grams', 100)));
  v_id := gen_random_uuid();
  begin
    perform nutri.mcp_write('create_recipe', v_payload, v_id);
    raise exception 'Foreign recipe ingredient accepted';
  exception when insufficient_privilege then null;
  end;
  if exists (select 1 from nutri.recipes where name = 'MCP recipe')
     or exists (select 1 from nutri_sync.offline_mutation_receipts where owner = v_owner and id = v_id) then
    raise exception 'Failed recipe left a header or receipt';
  end if;
  v_payload := jsonb_set(v_payload, '{items,0,food_id}', to_jsonb(v_food));
  v_original := nutri.mcp_write('create_recipe', v_payload, v_id);
  if v_original->>'kcal' is null or (v_original->>'kcal')::numeric <> 125
     or nutri.mcp_write('create_recipe', v_payload, v_id) is distinct from v_original
     or (select count(*) from nutri.recipes where name = 'MCP recipe') <> 1 then
    raise exception 'Recipe retry duplicated a recipe or used incorrect totals';
  end if;

  -- From 036 onward diary writes require an existing section for each owner.
  insert into nutri.meal_labels (name) values ('QA');
  v_payload := jsonb_build_object('food_id', v_food, 'grams', 150, 'label', 'QA', 'day', v_day);
  v_id := gen_random_uuid();
  v_original := nutri.mcp_write('log_entry', v_payload, v_id);
  if nutri.mcp_write('log_entry', v_payload, v_id) is distinct from v_original
     or (select count(*) from nutri.entries where food_id = v_food) <> 1 then
    raise exception 'Diary retry duplicated the entry';
  end if;
  begin
    perform nutri.mcp_write('log_entry', jsonb_set(v_payload, '{grams}', '200'), v_id);
    raise exception 'Different diary entry accepted with same operation ID';
  exception when sqlstate 'PT409' then null;
  end;
  perform nutri.mcp_write('log_entry', v_payload);
  if (select count(*) from nutri.entries where food_id = v_food) <> 2 then
    raise exception 'Legacy clients cannot write without an operation ID';
  end if;

  perform set_config('request.jwt.claim.sub', v_other::text, true);
  insert into nutri.meal_labels (name) values ('QA');
  v_result := nutri.mcp_write('log_entry', jsonb_set(v_payload, '{food_id}', to_jsonb(v_other_food)), v_id);
  if v_result->0->>'owner' is distinct from v_other::text or (select count(*) from nutri.entries) <> 1 then
    raise exception 'Diary receipt leaked across owners';
  end if;
end $$;
select 'MCP write receipts, ownership, measurement patch, target patch and recipe rollback' as passed;
rollback;
