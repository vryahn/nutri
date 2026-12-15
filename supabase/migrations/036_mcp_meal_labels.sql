-- A confirmed operation keeps its original canonical name even if its section
-- changes later. Only the receipt owner can read this projection through RLS.
alter table nutri_sync.offline_mutation_receipts add column mcp_meal_label text;
create view nutri.mcp_entry_labels with (security_invoker = true) as
  select id, mcp_meal_label as name from nutri_sync.offline_mutation_receipts
  where owner = (select auth.uid()) and mcp_meal_label is not null;
revoke all on nutri.mcp_entry_labels from public, anon, authenticated;
grant select on nutri.mcp_entry_labels to authenticated;

-- Preserve migration 035 and the public REST log_entry contract. Only the MCP
-- caller locks an existing active row before invoking that RPC's upsert.
do $migration$
declare
  definition text := pg_get_functiondef('nutri.mcp_write(text,jsonb,uuid)'::regprocedure);
  receipt constant text := $old$    insert into nutri_sync.offline_mutation_receipts (owner, id, fingerprint)
    values (v_owner, p_id, v_fingerprint) on conflict (owner, id) do nothing;$old$;
  entry constant text := $old$    when 'log_entry' then$old$;
begin
  if length(definition) - length(replace(definition, receipt, '')) <> length(receipt)
    or length(definition) - length(replace(definition, entry, '')) <> length(entry) then
    raise exception 'Unexpected mcp_write definition for meal sections';
  end if;
  definition := replace(definition, receipt, $new$    insert into nutri_sync.offline_mutation_receipts (owner, id, fingerprint, mcp_meal_label)
    values (v_owner, p_id, v_fingerprint, case when p_tool = 'log_entry' then p_payload->>'label' end)
    on conflict (owner, id) do nothing;$new$);
  execute replace(definition, entry, $new$    when 'create_meal_label' then
      if jsonb_typeof(p_payload->'name') is distinct from 'string'
        or btrim(p_payload->>'name') = '' or btrim(p_payload->>'name') <> p_payload->>'name' then
        raise exception 'Nombre de sección inválido' using errcode = '22023';
      end if;
      insert into nutri.meal_labels (owner, name, sort_order)
        select v_owner, p_payload->>'name', coalesce(max(sort_order), 0) + 1
        from nutri.meal_labels where owner = v_owner and archived_at is null
        on conflict (owner, name) do nothing returning id into v_id;
      if v_id is null and not exists (
        select 1 from nutri.meal_labels where owner = v_owner and name = p_payload->>'name' and archived_at is null
      ) then
        raise exception 'La sección está archivada. Revísala en Nutri.' using errcode = 'PT409';
      end if;
      v_result := jsonb_build_object('name', p_payload->>'name', 'created', v_id is not null);

    when 'log_entry' then
      if p_payload->>'label' is not null then
        perform id from nutri.meal_labels
          where owner = v_owner and name = p_payload->>'label' and archived_at is null for update;
        if not found then
          raise exception 'La sección ya no está activa. Consulta get_day.labels.' using errcode = 'PT409';
        end if;
      end if;$new$);
end;
$migration$;
