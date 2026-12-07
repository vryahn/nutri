-- Run in one session with Nutri migrations applied. All fixtures roll back.
begin;
insert into auth.users (id) values
  ('03100000-0000-4000-8000-000000000001'),
  ('03100000-0000-4000-8000-000000000002');
set local role authenticated;
select set_config('request.jwt.claim.sub', '03100000-0000-4000-8000-000000000001', true);

do $$
declare
  v_owner uuid := auth.uid();
  v_other uuid := '03100000-0000-4000-8000-000000000002';
  v_op uuid := gen_random_uuid();
  v_food uuid := gen_random_uuid();
  v_recipe uuid := gen_random_uuid();
  v_entry uuid := gen_random_uuid();
  v_label uuid := gen_random_uuid();
  v_other_label uuid := gen_random_uuid();
  v_body uuid := gen_random_uuid();
  v_day date := '2099-06-07';
  v_payload jsonb;
  v_filter jsonb;
  v_receipt jsonb;
  v_edit jsonb;
  v_recipe_filter jsonb;
  v_version jsonb;
begin
  if has_function_privilege('anon', 'nutri.offline_mutation(uuid,text,text,jsonb,jsonb,jsonb,text)', 'EXECUTE') then
    raise exception 'Offline RPC executable without a user session';
  end if;

  v_payload := jsonb_build_object('id', v_food, 'name', 'Offline fixture', 'owner', v_other, 'kcal', 100);
  v_receipt := nutri.offline_mutation(v_op, 'insert', 'foods', v_payload);
  if v_receipt->'value'->0->>'owner' is distinct from v_owner::text
     or v_receipt is distinct from nutri.offline_mutation(v_op, 'insert', 'foods', v_payload) then
    raise exception 'Retry changed the response or wrote another owner';
  end if;
  begin
    perform nutri.offline_mutation(v_op, 'insert', 'foods', v_payload || '{"kcal":120}');
    raise exception 'Same operation identifier accepted a different intent';
  exception when sqlstate 'PT409' then null; end;

  v_filter := jsonb_build_object('id', 'eq.' || v_food);
  v_edit := nutri.offline_mutation(gen_random_uuid(), 'update', 'foods', '{"kcal":140}', v_filter, '{"kcal":100}');
  if v_edit->'value'->0->>'kcal' <> '140' then raise exception 'Food update did not return the confirmed value'; end if;
  begin
    perform nutri.offline_mutation(gen_random_uuid(), 'update', 'foods', '{"kcal":160}', v_filter, '{"kcal":100}');
    raise exception 'Stale food edit overwrote the current version';
  exception when sqlstate 'PT409' then null; end;
  if nutri.offline_mutation(v_op, 'insert', 'foods', v_payload) is distinct from v_receipt then
    raise exception 'Retry after a later change did not return its original receipt';
  end if;

  v_payload := jsonb_build_object('p_creation_id', v_recipe, 'p_name', 'Offline recipe', 'p_cooked_weight_g', 100,
    'p_items', jsonb_build_array(jsonb_build_object('food_id', v_food, 'grams', 100)), 'p_source', 'manual', 'p_portions', '[]'::jsonb);
  v_edit := nutri.offline_mutation(gen_random_uuid(), 'rpc', 'save_recipe_checked', v_payload);
  v_version := v_edit#>'{snapshots,recipe,revision}';
  if v_edit->>'value' is distinct from v_recipe::text or v_version is null then
    raise exception 'Recipe receipt did not include its saved revision';
  end if;
  v_recipe_filter := jsonb_build_object('p_recipe_id', v_recipe);
  perform nutri.offline_mutation(gen_random_uuid(), 'rpc', 'save_recipe_checked',
    (v_payload - 'p_creation_id') || v_recipe_filter || jsonb_build_object('p_expected', v_version, 'p_name', 'Recipe changed'));
  begin
    perform nutri.offline_mutation(gen_random_uuid(), 'rpc', 'delete_recipe_with_snapshot',
      v_recipe_filter, '{}', jsonb_build_object('revision', v_version));
    raise exception 'Stale recipe delete succeeded';
  exception when sqlstate 'PT409' then null; end;

  perform nutri.offline_mutation(gen_random_uuid(), 'insert', 'meal_labels', jsonb_build_object('id', v_label, 'name', 'Offline label'));
  perform nutri.offline_mutation(gen_random_uuid(), 'insert', 'meal_labels', jsonb_build_object('id', v_other_label, 'name', 'Other label', 'sort_order', 2));
  v_filter := jsonb_build_object('id', 'in.(' || v_label || ',' || v_other_label || ')');
  begin
    perform nutri.offline_mutation(gen_random_uuid(), 'update', 'meal_labels', '{"sort_order":3}', v_filter,
      jsonb_build_array(jsonb_build_object('id', v_label, 'sort_order', 0), jsonb_build_object('id', v_other_label, 'sort_order', 1)));
    raise exception 'A stale batch applied partially';
  exception when sqlstate 'PT409' then null; end;
  if exists(select 1 from nutri.meal_labels where id in (v_label, v_other_label) and sort_order = 3) then
    raise exception 'Stale batch changed a row before detecting conflict';
  end if;
  v_filter := jsonb_build_object('id', 'eq.' || v_label);
  perform nutri.offline_mutation(gen_random_uuid(), 'update', 'meal_labels',
    '{"archived_at":"2099-06-07T12:00:00.000Z"}', v_filter);
  perform nutri.offline_mutation(gen_random_uuid(), 'update', 'meal_labels',
    '{"archived_at":null}', v_filter, '{"archived_at":"2099-06-07T12:00:00.000Z"}');
  perform nutri.offline_mutation(gen_random_uuid(), 'insert', 'entries', jsonb_build_array(jsonb_build_object(
    'id', v_entry, 'day', v_day, 'recipe_id', v_recipe, 'meal_label_id', v_label, 'grams', 125)));
  if (select kcal from nutri.entry_nutrients where id = v_entry) is distinct from 175::numeric then
    raise exception 'Queued dependencies produced the wrong intake value';
  end if;
  v_edit := nutri.offline_mutation(gen_random_uuid(), 'delete', 'entries', null, jsonb_build_object('id', 'in.(' || v_entry || ')'));
  if v_edit#>>'{value,0,id}' is distinct from v_entry::text or exists(select 1 from nutri.entries where id = v_entry) then
    raise exception 'Batch filter deleted the wrong rows or returned no result';
  end if;

  begin
    perform nutri.offline_mutation(gen_random_uuid(), 'insert', 'entries', jsonb_build_array(
      jsonb_build_object('id', v_entry, 'day', v_day, 'food_id', v_food, 'grams', 100),
      jsonb_build_object('day', v_day, 'food_id', v_food, 'grams', -100)));
    raise exception 'Invalid second entry in a batch was accepted';
  exception when check_violation then null; end;
  if exists(select 1 from nutri.entries where id = v_entry) then raise exception 'Entry batch applied partially'; end if;

  v_payload := jsonb_build_object('id', v_body, 'day', v_day, 'metrics', '{"peso":75}'::jsonb, 'note', 'Keep');
  perform nutri.offline_mutation(gen_random_uuid(), 'upsert', 'body_metrics', v_payload, '{}', null, 'owner,day');
  perform nutri.offline_mutation(gen_random_uuid(), 'upsert', 'body_metrics',
    jsonb_build_object('id', gen_random_uuid(), 'day', v_day, 'metrics', '{"peso":74}'::jsonb), '{}', null, 'owner,day');
  if (select metrics->>'peso' from nutri.body_metrics where id = v_body and note = 'Keep') is distinct from '74' then
    raise exception 'Measurement upsert changed identity or erased absent columns';
  end if;
  v_edit := nutri.offline_mutation(gen_random_uuid(), 'update', 'body_metrics', '{"note":null}',
    jsonb_build_object('id', 'eq.' || v_body, 'metrics', 'eq.{"peso":74}'));
  if v_edit#>>'{value,0,id}' is distinct from v_body::text then raise exception 'Checked measurement update failed'; end if;

  v_edit := nutri.offline_mutation(gen_random_uuid(), 'rpc', 'save_target_override_checked', jsonb_build_object(
    'p_row', jsonb_build_object('owner', v_owner, 'day', v_day, 'kcal', 1900), 'p_expected', null));
  if v_edit#>>'{snapshots,targets,0,_revision}' is null or v_edit#>>'{snapshots,targets,0,day}' <> v_day::text then
    raise exception 'Targets confirmation did not include its generated identity and revision';
  end if;

  perform nutri.offline_mutation(gen_random_uuid(), 'rpc', 'merge_prefs', '{"patch":{"units":"us"}}', '{}', '{"units":null}');
  begin
    perform nutri.offline_mutation(gen_random_uuid(), 'rpc', 'merge_prefs', '{"patch":{"units":"metric"}}', '{}', '{"units":null}');
    raise exception 'Stale preference overwrite succeeded';
  exception when sqlstate 'PT409' then null; end;

  perform set_config('request.jwt.claim.sub', v_other::text, true);
  if exists(select 1 from nutri_sync.offline_mutation_receipts where id = v_op) then raise exception 'Other account can read receipt'; end if;
  begin
    perform nutri.offline_mutation(v_op, 'delete', 'foods', null, v_filter);
    raise exception 'Other account deleted private food';
  exception when sqlstate 'PT409' then null; end;
  if exists(select 1 from nutri_sync.offline_mutation_receipts where id = v_op) then raise exception 'Failed write left a receipt'; end if;
end $$;

rollback;
