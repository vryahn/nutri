-- Preserve existing RPC signatures. MCP uses one transaction to write and record an optional receipt.
create function nutri.mcp_write(p_tool text, p_payload jsonb, p_id uuid default null)
returns jsonb
language plpgsql security invoker set search_path = '' as $$
declare
  v_owner uuid := (select auth.uid());
  v_time_zone text := coalesce(nullif(btrim(p_payload->>'time_zone'), ''), 'America/Mexico_City');
  v_today date;
  v_day date;
  v_fingerprint bytea;
  v_receipt nutri_sync.offline_mutation_receipts;
  v_result jsonb;
  v_id uuid;
  v_metrics jsonb;
  v_expected_metrics jsonb;
  v_measurement nutri.body_metrics;
  v_target record;
  v_target_row nutri.targets;
  v_bounds jsonb;
  v_bound_keys text[];
  v_count integer := 0;
begin
  if v_owner is null then raise exception 'Authentication required' using errcode = '28000'; end if;
  if jsonb_typeof(p_payload) is distinct from 'object' then
    raise exception 'Invalid MCP write payload' using errcode = '22023';
  end if;

  if p_id is not null then
    -- Fingerprint the supplied payload, so an omitted day remains retryable after midnight.
    v_fingerprint := sha256(convert_to(jsonb_build_array('mcp', p_tool, p_payload)::text, 'UTF8'));
    insert into nutri_sync.offline_mutation_receipts (owner, id, fingerprint)
    values (v_owner, p_id, v_fingerprint) on conflict (owner, id) do nothing;
    if not found then
      select * into strict v_receipt from nutri_sync.offline_mutation_receipts
      where owner = v_owner and id = p_id;
      if v_receipt.fingerprint is distinct from v_fingerprint then
        raise exception 'Operation identifier already used' using errcode = 'PT409';
      end if;
      return v_receipt.result;
    end if;
  end if;

  if not exists (select 1 from pg_catalog.pg_timezone_names z where z.name = v_time_zone) then
    raise exception 'Invalid MCP time zone' using errcode = '22023';
  end if;
  v_today := (now() at time zone v_time_zone)::date;
  v_day := coalesce(nullif(p_payload->>'day', '')::date, v_today);
  if not isfinite(v_day) then raise exception 'Invalid MCP write date' using errcode = '22023'; end if;

  case p_tool
    when 'log_entry' then
      select coalesce(jsonb_agg(to_jsonb(e)), '[]'::jsonb) into v_result
      from nutri.log_entry((p_payload->>'grams')::numeric, p_payload->>'item', p_payload->>'label',
        v_day, (p_payload->>'food_id')::uuid, (p_payload->>'recipe_id')::uuid) e;

    when 'create_recipe' then
      v_id := nutri.save_recipe_checked(null, p_payload->>'name', (p_payload->>'cooked_weight_g')::numeric,
        p_payload->'portions', 'ia_personal', p_payload->'items', null);
      select (to_jsonb(n) - 'recipe_id') || jsonb_build_object('id', r.id, 'name', r.name)
      into strict v_result
      from nutri.recipes r join nutri.recipe_per_100g n on n.recipe_id = r.id
      where r.id = v_id and r.owner = v_owner;

    when 'log_measurement' then
      v_metrics := p_payload->'metrics';
      v_expected_metrics := coalesce(p_payload->'expected_metrics', '{}'::jsonb);
      if jsonb_typeof(v_metrics) is distinct from 'object' or v_metrics = '{}'::jsonb
         or jsonb_typeof(v_expected_metrics) is distinct from 'object' then
        raise exception 'Invalid measurement fields' using errcode = '22023';
      end if;
      if exists (
        select 1 from (
          select * from jsonb_each(v_metrics) union all select * from jsonb_each(v_expected_metrics)
        ) m where jsonb_typeof(m.value) <> 'number' or m.value < '0'::jsonb
      ) or exists (
        select 1 from jsonb_object_keys(v_expected_metrics) e(key) where not (v_metrics ? e.key)
      ) then
        raise exception 'Invalid measurement fields' using errcode = '22023';
      end if;

      if v_expected_metrics = '{}'::jsonb then
        insert into nutri.body_metrics (owner, day, metrics)
        values (v_owner, v_day, v_metrics)
        on conflict (owner, day) do nothing returning * into v_measurement;
      end if;
      if v_measurement.id is null then
        -- Check accepted edits against the latest locked row. Equal values are safe to repeat.
        select * into v_measurement from nutri.body_metrics
        where owner = v_owner and day = v_day for update;
        if not found or jsonb_typeof(v_measurement.metrics) is distinct from 'object' or exists (
          select 1 from jsonb_each(v_metrics) m
          where nullif(v_measurement.metrics->m.key, 'null'::jsonb) is distinct from m.value
            and nullif(v_measurement.metrics->m.key, 'null'::jsonb) is distinct from v_expected_metrics->m.key
        ) then
          raise exception 'La medición cambió. Lee los valores actuales y confirma los valores previos para corregirla.'
            using errcode = 'PT409';
        end if;
        update nutri.body_metrics set metrics = v_measurement.metrics || v_metrics
        where id = v_measurement.id and owner = v_owner returning * into v_measurement;
      end if;
      v_result := jsonb_build_object('id', v_measurement.id, 'day', v_measurement.day, 'metrics', v_measurement.metrics);

    when 'set_target_bounds' then
      if jsonb_typeof(p_payload->'bounds') is distinct from 'object' then
        raise exception 'Invalid target bounds' using errcode = '22023';
      end if;
      select coalesce(array_agg(key), '{}'::text[]),
        coalesce(jsonb_object_agg(key, value) filter (where value <> 'null'::jsonb), '{}'::jsonb)
      into v_bound_keys, v_bounds
      from jsonb_each(p_payload->'bounds');

      select t.*, (
        select jsonb_object_agg(s.id::text, to_jsonb(s)) from nutri.targets s
        where s.owner = v_owner and (
          (t.day is not null and s.id = t.id) or
          (t.day is null and s.dow is not null and s.valid_from = t.valid_from)
        )
      ) as original_rows, (
        select max(s.valid_from) from nutri.targets s
        where s.owner = v_owner and s.dow is not null and s.valid_from <= v_today
      ) as current_phase
      into v_target from nutri.targets t
      where t.owner = v_owner and (
        (t.day = v_day and (
          num_nonnulls(t.kcal, t.protein_g, t.carbs_g, t.fat_g) > 0
          or jsonb_path_exists(t.micros, '$.* ? (@ != null && (@.type() != "string" || @ != ""))')
          or jsonb_path_exists(t.bounds, '$.*.min ? (@ != null && (@.type() != "string" || @ != ""))')
          or jsonb_path_exists(t.bounds, '$.*.max ? (@ != null && (@.type() != "string" || @ != ""))')
        )) or (t.dow = extract(dow from v_day) and t.valid_from <= v_day)
      )
      order by (t.day is not null) desc, t.valid_from desc
      limit 1;
      if not found then
        v_result := jsonb_build_object('day', v_day, 'scope', null,
          'message', format('Sin objetivo que aplique al %s.', v_day));
      else
        if v_target.day is null and v_target.valid_from < v_target.current_phase then
          raise exception 'La fase que aplica al % ya terminó (aplica desde %); solo se editan la fase vigente, las programadas y los días específicos.',
            v_day, v_target.valid_from using errcode = 'PT409';
        end if;

        -- Match the editor's lock order and patch each row against its own bounds.
        for v_target_row in
          select t.* from nutri.targets t where t.owner = v_owner and (
            (v_target.day is not null and t.id = v_target.id and t.day = v_day) or
            (v_target.day is null and t.dow is not null and t.valid_from = v_target.valid_from)
          ) order by t.id for update
        loop
          if to_jsonb(v_target_row) is distinct from v_target.original_rows->(v_target_row.id::text) then
            raise exception 'Targets changed during edit' using errcode = 'PT409';
          end if;
          update nutri.targets t set bounds = (t.bounds - v_bound_keys) || v_bounds
          where t.owner = v_owner and t.id = v_target_row.id returning t.* into v_target_row;
          v_count := v_count + 1;
          if v_target_row.id = v_target.id then
            v_result := jsonb_build_object('day', v_day, 'bounds', v_target_row.bounds);
          end if;
        end loop;
        if v_result is null or v_count <> (select count(*) from jsonb_object_keys(v_target.original_rows)) then
          raise exception 'Targets changed during edit' using errcode = 'PT409';
        end if;
        if v_target.day is null then
          v_result := v_result || jsonb_build_object('scope', 'phase', 'valid_from', v_target.valid_from,
            'label', v_target.label, 'rows', v_count);
        else
          v_result := v_result || '{"scope":"override"}'::jsonb;
        end if;
      end if;

    else raise exception 'Invalid MCP write tool' using errcode = '22023';
  end case;

  if p_id is not null then
    update nutri_sync.offline_mutation_receipts set result = v_result where owner = v_owner and id = p_id;
  end if;
  return v_result;
end;
$$;

revoke all on function nutri.mcp_write(text, jsonb, uuid) from public, anon;
grant execute on function nutri.mcp_write(text, jsonb, uuid) to authenticated;

-- Rollback after reverting the MCP endpoint: drop function nutri.mcp_write(text, jsonb, uuid);
