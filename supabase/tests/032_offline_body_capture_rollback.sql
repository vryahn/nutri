begin;
insert into auth.users (id) values ('03200000-0000-4000-8000-000000000001'), ('03200000-0000-4000-8000-000000000002');
set local role authenticated;
select set_config('request.jwt.claim.sub', '03200000-0000-4000-8000-000000000001', true);

do $$
declare
  v_owner uuid := auth.uid();
  v_op uuid := gen_random_uuid();
  v_existing uuid := gen_random_uuid();
  v_day date := '2099-06-17';
  v_result jsonb;
begin
  if has_function_privilege('anon', 'nutri.offline_body_capture(uuid,date,jsonb,text)', 'EXECUTE') then
    raise exception 'Measurement capture allows unauthenticated writes';
  end if;

  v_result := nutri.offline_body_capture(v_op, v_day - 1, '{"peso_kg":0}', 'Primera nota');
  if v_result#>>'{value,0,id}' is distinct from v_op::text
    or v_result#>>'{value,0,metrics,peso_kg}' is distinct from '0'
    or v_result is distinct from nutri.offline_body_capture(v_op, v_day - 1, '{"peso_kg":0}', 'Primera nota') then
    raise exception 'First capture or matching replay did not preserve the row and zero';
  end if;

  insert into nutri.body_metrics (id, owner, day, metrics, note, photo_paths)
  values (v_existing, v_owner, v_day, '{"cintura_cm":80,"pecho_cm":null}', 'Nota anterior', '["fixture.jpg"]');
  v_result := nutri.offline_body_capture(gen_random_uuid(), v_day, '{"peso_kg":75,"pecho_cm":98}');
  if v_result#>>'{value,0,id}' is distinct from v_existing::text or v_result#>>'{value,0,note}' is distinct from 'Nota anterior'
    or v_result#>>'{value,0,metrics,cintura_cm}' is distinct from '80'
    or v_result#>>'{value,0,metrics,pecho_cm}' is distinct from '98'
    or v_result#>>'{value,0,photo_paths,0}' is distinct from 'fixture.jpg' then
    raise exception 'Partial capture discarded existing measurement details';
  end if;

  begin
    perform nutri.offline_body_capture(gen_random_uuid(), v_day, '{"cintura_cm":82,"biceps_izq_cm":31}');
    raise exception 'Existing field overwritten without a baseline';
  exception when sqlstate 'PT409' then null; end;
  begin
    perform nutri.offline_body_capture(gen_random_uuid(), v_day, '{}', 'Otra nota');
    raise exception 'Existing note overwritten without a baseline';
  exception when sqlstate 'PT409' then null; end;
  if (select metrics ? 'biceps_izq_cm' from nutri.body_metrics where id = v_existing) then
    raise exception 'A conflicting capture was partly applied';
  end if;

  perform set_config('request.jwt.claim.sub', '03200000-0000-4000-8000-000000000002', true);
  v_result := nutri.offline_body_capture(gen_random_uuid(), v_day, '{"peso_kg":65}');
  if v_result#>>'{value,0,metrics,cintura_cm}' is not null or v_result#>>'{value,0,id}' = v_existing::text then
    raise exception 'Capture consulted another account';
  end if;
end $$;

rollback;
