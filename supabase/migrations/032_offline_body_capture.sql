-- Capture a day without assuming that a missing local snapshot means the day is empty.
create function nutri.offline_body_capture(p_id uuid, p_day date, p_metrics jsonb, p_note text default null)
returns jsonb
language plpgsql security invoker set search_path = '' as $$
declare
  v_owner uuid := (select auth.uid());
  v_note text := nullif(btrim(p_note), '');
  v_fingerprint bytea;
  v_receipt nutri_sync.offline_mutation_receipts;
  v_row nutri.body_metrics;
  v_result jsonb;
begin
  if v_owner is null then raise exception 'Authentication required' using errcode = '28000'; end if;
  if p_id is null or p_day is null or not isfinite(p_day) or jsonb_typeof(p_metrics) is distinct from 'object' then
    raise exception 'Invalid measurement capture' using errcode = '22023';
  end if;
  if (p_metrics = '{}' and v_note is null) or exists (
    select 1 from jsonb_each(p_metrics) m where jsonb_typeof(m.value) <> 'number' or m.value < '0'::jsonb
  ) then
    raise exception 'Invalid measurement fields' using errcode = '22023';
  end if;

  v_fingerprint := sha256(convert_to(jsonb_build_array('body_capture', p_day, p_metrics, v_note)::text, 'UTF8'));
  insert into nutri_sync.offline_mutation_receipts (owner, id, fingerprint)
  values (v_owner, p_id, v_fingerprint) on conflict (owner, id) do nothing;
  if not found then
    select * into strict v_receipt from nutri_sync.offline_mutation_receipts where owner = v_owner and id = p_id;
    if v_receipt.fingerprint is distinct from v_fingerprint then
      raise exception 'Operation identifier already used' using errcode = 'PT409';
    end if;
    return v_receipt.result;
  end if;

  -- The local ID becomes the row ID for a new day. An existing day keeps its ID.
  insert into nutri.body_metrics (id, owner, day, metrics, note)
  values (p_id, v_owner, p_day, p_metrics, v_note)
  on conflict (owner, day) do nothing returning * into v_row;
  if not found then
    select * into v_row from nutri.body_metrics where owner = v_owner and day = p_day for update;
    if not found or jsonb_typeof(v_row.metrics) is distinct from 'object' then
      raise exception 'Measurement day changed' using errcode = 'PT409';
    end if;
    if (v_note is not null and nullif(btrim(v_row.note), '') is not null and v_row.note is distinct from v_note)
      or exists (select 1 from jsonb_each(p_metrics) m
        where v_row.metrics ? m.key and v_row.metrics->m.key <> 'null'::jsonb and v_row.metrics->m.key is distinct from m.value) then
      raise exception 'Measurement fields changed' using errcode = 'PT409';
    end if;
    update nutri.body_metrics set metrics = v_row.metrics || p_metrics, note = coalesce(v_note, v_row.note)
    where id = v_row.id and owner = v_owner returning * into v_row;
  end if;

  v_result := jsonb_build_object('value', jsonb_build_array(to_jsonb(v_row)), 'snapshots', '{}'::jsonb);
  update nutri_sync.offline_mutation_receipts set result = v_result where owner = v_owner and id = p_id;
  return v_result;
end;
$$;

revoke all on function nutri.offline_body_capture(uuid, date, jsonb, text) from public, anon;
grant execute on function nutri.offline_body_capture(uuid, date, jsonb, text) to authenticated;
