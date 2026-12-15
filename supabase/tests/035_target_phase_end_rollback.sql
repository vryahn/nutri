-- Run on a disposable database with migration 035. All writes roll back.
begin;
insert into auth.users (id) values
  ('03500000-0000-4000-8000-000000000001'),
  ('03500000-0000-4000-8000-000000000002');
set local role authenticated;
select set_config('request.jwt.claim.sub', '03500000-0000-4000-8000-000000000001', true);

do $$
declare
  december date := '2099-12-31';
  january date := '2100-01-01';
  start_date date := '2099-12-12';
  operation uuid := gen_random_uuid();
  patch jsonb := '{"bounds":{"kcal":{"max":2000}}}';
  result jsonb;
begin
  insert into nutri.targets (dow, valid_from, kcal, rules)
    select d, start_date, 2078, jsonb_build_object('valid_until', december)
    from generate_series(0, 6) d;
  insert into nutri.targets (dow, valid_from, kcal)
    select d, '2099-12-01', 1800 from generate_series(0, 6) d;

  result := nutri.mcp_write('set_target_bounds', patch || jsonb_build_object('day', december));
  if result->>'rows' is distinct from '7' or result->>'valid_from' is distinct from start_date::text then
    raise exception 'The end date did not resolve to the current phase';
  end if;
  perform nutri.save_targets_wizard(
    start_date,
    (select jsonb_agg(jsonb_build_object('dow', d, 'valid_from', start_date, 'owner', auth.uid(), 'kcal', 2100))
       from generate_series(0, 6) d),
    '[]'::jsonb,
    (select jsonb_agg(row->>'revision') from jsonb_array_elements(nutri.targets_wizard_snapshot()) row
       where row->>'valid_from' = start_date::text),
    true
  );
  if (select count(*) from nutri.targets where valid_from = start_date
      and rules->>'valid_until' = december::text and kcal = 2100) <> 7 then
    raise exception 'Replacing a phase in the wizard removed its end date';
  end if;
  begin
    perform nutri.mcp_write('set_target_bounds', patch || jsonb_build_object('day', january), operation);
    raise exception 'The expired phase accepted a bounds edit';
  exception when sqlstate 'PT409' then
    if sqlerrm not like 'Referencia vencida.%' then raise; end if;
  end;
  if exists (select 1 from nutri_sync.offline_mutation_receipts where id = operation)
     or exists (select 1 from nutri.targets where valid_from = '2099-12-01' and bounds <> '{}'::jsonb) then
    raise exception 'An expired write left a receipt or revived an old phase';
  end if;

  insert into nutri.targets (day, kcal) values (january, 2200);
  result := nutri.mcp_write('set_target_bounds', patch || jsonb_build_object('day', january), operation);
  if result->>'scope' is distinct from 'override' then raise exception 'The end date hid the override'; end if;
  delete from nutri.targets where day = january;

  insert into nutri.targets (dow, valid_from, kcal)
    select d, january, 2200 from generate_series(0, 6) d;
  result := nutri.mcp_write('set_target_bounds', patch || jsonb_build_object('day', january));
  if result->>'valid_from' is distinct from january::text then raise exception 'The successor did not take effect'; end if;

  perform set_config('request.jwt.claim.sub', '03500000-0000-4000-8000-000000000002', true);
  insert into nutri.targets (dow, valid_from, kcal)
    select d, start_date, 1900 from generate_series(0, 6) d;
  result := nutri.mcp_write('set_target_bounds', patch || jsonb_build_object('day', january));
  if result->>'valid_from' is distinct from start_date::text then raise exception 'The limit affected another account'; end if;
  begin
    update nutri.targets set rules = '{"valid_until":"2100-02-29"}';
    raise exception 'An invalid calendar date was accepted';
  exception when check_violation then null;
  end;
end $$;
select 'Phase end is inclusive and isolated, with override and successor precedence' as passed;
rollback;
