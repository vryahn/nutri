-- Temporary fixtures only. The transaction must never be committed.
begin;
select set_config('request.jwt.claim.sub', (select id::text from auth.users where not is_anonymous order by id limit 1), true);
select set_config('nutri_qa.other', (select id::text from auth.users where not is_anonymous order by id offset 1 limit 1), true);
set local role authenticated;
do $test$
declare
  label text := 'QA-' || gen_random_uuid();
  op uuid := gen_random_uuid();
  food uuid;
  payload jsonb;
  saved jsonb;
  position_before integer;
begin
  if auth.uid() is null or nullif(current_setting('nutri_qa.other'), '') is null then
    raise exception 'Two test accounts required';
  end if;
  insert into nutri.foods (name, kcal) values (label, 100) returning id into food;
  payload := jsonb_build_object('food_id', food, 'grams', 20, 'label', label, 'day', '2099-04-15');
  begin
    perform nutri.mcp_write('log_entry', payload, op);
    raise exception 'Implicit creation succeeded';
  exception when sqlstate 'PT409' then null;
  end;
  if exists (select from nutri.meal_labels where name = label)
    or exists (select from nutri_sync.offline_mutation_receipts where id = op) then
    raise exception 'Rejected call left a label or receipt';
  end if;
  select coalesce(max(sort_order),0) into position_before from nutri.meal_labels where archived_at is null;
  saved := nutri.mcp_write('create_meal_label', jsonb_build_object('name', label));
  if saved->>'created' is distinct from 'true'
    or not exists (select from nutri.meal_labels where name = label and sort_order = position_before + 1) then
    raise exception 'Creation failed or wrong order';
  end if;
  if nutri.mcp_write('create_meal_label', jsonb_build_object('name', label))->>'created' is distinct from 'false' then
    raise exception 'Duplicate creation';
  end if;
  saved := nutri.mcp_write('log_entry', payload, op);
  if (saved->0->>'meal_label_id')::uuid is distinct from (select id from nutri.meal_labels where name = label) then
    raise exception 'Wrong section';
  end if;
  update nutri.meal_labels set name = label || '-changed', archived_at = now() where name = label;
  if (select name from nutri.mcp_entry_labels where id = op) is distinct from label
     or nutri.mcp_write('log_entry', payload, op) is distinct from saved then
    raise exception 'Receipt replay after rename failed';
  end if;
  begin
    perform nutri.mcp_write('log_entry', payload || '{"grams":21}', op);
    raise exception 'Changed payload accepted';
  exception when sqlstate 'PT409' then null;
  end;
  label := label || '-changed';
  begin
    perform nutri.mcp_write('log_entry', payload || jsonb_build_object('label',label));
    raise exception 'Implicit revival';
  exception when sqlstate 'PT409' then null;
  end;
  begin
    perform nutri.mcp_write('create_meal_label', jsonb_build_object('name',label));
    raise exception 'Archived section restored';
  exception when sqlstate 'PT409' then null;
  end;
  if (select count(*) from nutri.entries where food_id = food) <> 1 then raise exception 'Duplicate entry'; end if;
  perform set_config('request.jwt.claim.sub', current_setting('nutri_qa.other'), true);
  if exists (select from nutri.mcp_entry_labels where id = op) then raise exception 'Receipt leaked'; end if;
end;
$test$;
select 'MCP labels, ownership, order, atomic guard and replay OK' as passed;
rollback;
