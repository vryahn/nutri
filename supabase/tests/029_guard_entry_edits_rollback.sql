-- Run after migration 029. All fixtures are rolled back.
begin;

insert into auth.users(id) values
  ('00000000-0000-4000-8000-000000000290'),
  ('00000000-0000-4000-8000-000000000291');

set local role authenticated;
select set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-000000000290', true);
select set_config('request.jwt.claims', '{"sub":"00000000-0000-4000-8000-000000000290","role":"authenticated"}', true);

do $$
declare
  fixture_id uuid := '00000000-0000-4000-8000-000000000292';
  first_edit uuid := '00000000-0000-4000-8000-000000000293';
  second_edit uuid := '00000000-0000-4000-8000-000000000294';
  label_id uuid := '00000000-0000-4000-8000-000000000295';
  food uuid;
  initial jsonb;
  confirmed jsonb;
  latest jsonb;
begin
  insert into nutri.foods(name, kcal, protein_g, carbs_g, fat_g) values ('QA 029', 100, 5, 10, 2) returning id into food;
  insert into nutri.meal_labels(id, name) values (label_id, 'QA 029');
  insert into nutri.entries(id, day, food_id, grams, sort_order) values (fixture_id, '2026-01-01', food, 100, 0);
  select to_jsonb(n) into initial from nutri.entry_nutrients n where n.id = fixture_id;
  confirmed := nutri.edit_entry(fixture_id, first_edit, initial, '{"grams":175}');
  if confirmed->>'edit_revision' <> first_edit::text or (confirmed->>'grams')::numeric <> 175
     or (confirmed->>'kcal')::numeric <> 175 then
    raise exception 'The first edit did not update its amount and nutrients';
  end if;
  if nutri.edit_entry(fixture_id, first_edit, initial, '{"grams":175}') is distinct from confirmed then
    raise exception 'The retry did not acknowledge the initial edit';
  end if;

  begin
    perform nutri.edit_entry(fixture_id, second_edit, initial, '{"grams":160}');
    raise exception 'An obsolete editor changed the confirmed amount';
  exception when sqlstate 'PT409' then null;
  end;

  perform nutri.reorder_entries('2026-01-01', jsonb_build_array(jsonb_build_object('id', fixture_id, 'sort_order', 3, 'meal_label_id', label_id)));
  latest := nutri.edit_entry(fixture_id, second_edit, confirmed, '{"grams":100}');
  if (latest->>'grams')::numeric <> 100 or (latest->>'sort_order')::int <> 3 or latest->>'meal_label_id' <> label_id::text then
    raise exception 'The edit changed an independent move';
  end if;
  begin
    perform nutri.edit_entry(fixture_id, first_edit, initial, '{"grams":175}');
    raise exception 'A delayed replay overwrote the newer amount after an ABA change';
  exception when sqlstate 'PT409' then null;
  end;
  begin
    perform nutri.edit_entry(fixture_id, gen_random_uuid(), confirmed, '{"meal_label_id":null}');
    raise exception 'A stale editor removed a newer label';
  exception when sqlstate 'PT409' then null;
  end;
  begin
    perform nutri.edit_entry(fixture_id, gen_random_uuid(), latest, '{"grams":-1}');
    raise exception 'An invalid amount was accepted';
  exception when check_violation then null;
  end;

  perform set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-000000000291', true);
  perform set_config('request.jwt.claims', '{"sub":"00000000-0000-4000-8000-000000000291","role":"authenticated"}', true);
  begin
    perform nutri.edit_entry(fixture_id, gen_random_uuid(), latest, '{"grams":160}');
    raise exception 'A second owner could edit the fixture';
  exception when sqlstate 'PT409' then null;
  end;
end;
$$;

rollback;
