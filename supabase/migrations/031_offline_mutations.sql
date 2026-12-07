-- Keep receipts with the Nutri backup, outside PostgREST's exposed schemas.
-- The receipt and the data change commit together, even for old deferred writes.
create schema nutri_sync;
revoke all on schema nutri_sync from public, anon, authenticated;
grant usage on schema nutri_sync to authenticated;

create table nutri_sync.offline_mutation_receipts (
  owner uuid not null references auth.users(id) on delete cascade,
  id uuid not null,
  fingerprint bytea not null,
  result jsonb,
  primary key (owner, id)
);

alter table nutri_sync.offline_mutation_receipts enable row level security;
revoke all on nutri_sync.offline_mutation_receipts from public, anon, authenticated;
grant select, insert, update (result) on nutri_sync.offline_mutation_receipts to authenticated;
create policy offline_receipts_owner on nutri_sync.offline_mutation_receipts
  for all to authenticated using (owner = (select auth.uid()))
  with check (owner = (select auth.uid()));

create function nutri.offline_mutation(
  p_id uuid, p_kind text, p_resource text, p_body jsonb default null,
  p_filter jsonb default '{}', p_expected jsonb default null, p_on_conflict text default null
) returns jsonb
language plpgsql security invoker set search_path = '' as $$
declare
  v_owner uuid := (select auth.uid());
  v_fingerprint bytea;
  v_receipt nutri_sync.offline_mutation_receipts;
  v_result jsonb;
  v_part jsonb;
  v_row jsonb;
  v_snapshots jsonb := '{}';
  v_allowed text[];
  v_filter record;
  v_where text;
  v_list text;
  v_columns text;
  v_values text;
  v_updates text;
  v_upsert text := '';
  v_query text;
  v_expected_count integer;
  v_returning constant text := ' returning to_jsonb(t) - ''embedding'' as row';
begin
  if v_owner is null then raise exception 'Authentication required' using errcode = '28000'; end if;
  if p_id is null or p_kind is null or p_resource is null
    or jsonb_typeof(p_filter) is distinct from 'object'
    or (p_expected is not null and jsonb_typeof(p_expected) not in ('object', 'array'))
    or (jsonb_typeof(p_expected) = 'array' and p_kind not in ('update', 'delete')) then
    raise exception 'Invalid offline operation' using errcode = '22023';
  end if;

  v_fingerprint := sha256(convert_to(jsonb_build_array(
    p_kind, p_resource, p_body, p_filter, p_expected, p_on_conflict
  )::text, 'UTF8'));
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

  if p_kind = 'rpc' then
    if jsonb_typeof(p_body) is distinct from 'object' then
      raise exception 'Invalid offline action payload' using errcode = '22023';
    end if;
    case p_resource
      when 'merge_prefs' then
        if p_expected is not null then
          -- Ensure a first preferences write is also serialized by the row lock.
          insert into nutri.prefs (owner, data) values (v_owner, '{}')
          on conflict (owner) do nothing;
          select data into v_row from nutri.prefs where owner = v_owner for update;
          if exists (select 1 from jsonb_each(p_expected) e
                     where coalesce(v_row->e.key, 'null'::jsonb) is distinct from e.value) then
            raise exception 'Preferences changed after review' using errcode = 'PT409';
          end if;
        end if;
        v_result := nutri.merge_prefs(p_body->'patch');
      when 'save_recipe_checked' then
        v_result := to_jsonb(nutri.save_recipe_checked(
          (p_body->>'p_recipe_id')::uuid, p_body->>'p_name', (p_body->>'p_cooked_weight_g')::numeric,
          p_body->'p_portions', p_body->>'p_source', p_body->'p_items', p_body->>'p_expected',
          coalesce(p_body->'p_new_foods', '[]'), (p_body->>'p_creation_id')::uuid));
      when 'delete_recipe_with_snapshot' then
        if p_expected ? 'revision' then
          perform 1 from nutri.recipes where id = (p_body->>'p_recipe_id')::uuid and owner = v_owner for update;
          perform 1 from nutri.recipe_items where recipe_id = (p_body->>'p_recipe_id')::uuid order by food_id for update;
          if nutri.recipe_edit_snapshot((p_body->>'p_recipe_id')::uuid)->'revision' is distinct from p_expected->'revision' then
            raise exception 'Recipe changed after review' using errcode = 'PT409';
          end if;
        end if;
        v_result := nutri.delete_recipe_with_snapshot((p_body->>'p_recipe_id')::uuid);
      when 'restore_recipe' then
        v_result := to_jsonb(nutri.restore_recipe(p_body->>'p_snapshot'));
      when 'save_target_phase_checked' then
        perform nutri.save_target_phase_checked((p_body->>'p_old_valid_from')::date,
          (p_body->>'p_new_valid_from')::date, p_body->'p_rows', p_body->'p_expected');
      when 'save_target_override_checked' then
        perform nutri.save_target_override_checked(p_body->'p_row', nullif(p_body->'p_expected', 'null'::jsonb));
      when 'delete_target_override' then
        if p_expected is not null then
          select to_jsonb(t) into v_row from nutri.targets t
          where t.id = (p_body->>'p_id')::uuid and t.owner = v_owner and t.day is not null for update;
          if v_row is null or exists (select 1 from jsonb_each(p_expected) e
                                     where v_row->e.key is distinct from e.value) then
            raise exception 'Date override changed after review' using errcode = 'PT409';
          end if;
        end if;
        v_result := to_jsonb(nutri.delete_target_override((p_body->>'p_id')::uuid));
        if v_result is null then raise exception 'Date override unavailable' using errcode = 'PT409'; end if;
      when 'restore_target_override' then
        perform nutri.restore_target_override(p_body->>'p_snapshot');
      when 'save_targets_wizard' then
        perform nutri.save_targets_wizard((p_body->>'p_valid_from')::date, p_body->'p_phase',
          p_body->'p_exceptions', p_body->'p_expected', (p_body->>'p_confirmed')::boolean);
      when 'edit_entry' then
        v_result := nutri.edit_entry((p_body->>'p_id')::uuid, (p_body->>'p_edit_id')::uuid,
          p_body->'p_expected', p_body->'p_changes');
      when 'reorder_entries' then
        perform nutri.reorder_entries((p_body->>'p_day')::date, p_body->'p_changes');
      else raise exception 'Unsupported offline action' using errcode = '22023';
    end case;
  else
    -- Both the table and columns are explicitly allowlisted. The caller cannot
    -- change ownership or write outside existing Postgres constraints and RLS.
    v_allowed := case p_resource
      when 'foods' then array['id','owner','name','brand','kcal','protein_g','carbs_g','fat_g','micros','source',
        'created_at','portions','density_g_ml','reviewed_at','embedding']
      when 'entries' then array['id','owner','day','meal_label_id','food_id','recipe_id','grams','created_at','sort_order','edit_revision']
      when 'recipes' then array['id','owner','name','cooked_weight_g','created_at','source','portions']
      when 'recipe_items' then array['recipe_id','food_id','grams']
      when 'targets' then array['id','owner','dow','day','valid_from','kcal','protein_g','carbs_g','fat_g','micros',
        'label','description','goal','bounds','rules','applied_rule']
      when 'body_metrics' then array['id','owner','day','metrics','note','created_at','photo_paths']
      when 'meal_labels' then array['id','owner','name','sort_order','archived_at']
    end;
    if v_allowed is null then raise exception 'Unsupported offline resource' using errcode = '22023'; end if;

    if p_resource in ('entries', 'recipe_items') and p_kind in ('insert', 'upsert', 'update') and exists (
      select 1 from jsonb_array_elements(
        case when jsonb_typeof(p_body) = 'array' then p_body else jsonb_build_array(p_body) end
      ) r
      where (r->>'food_id' is not null and not exists (select 1 from nutri.foods f
        where f.id = (r->>'food_id')::uuid and (f.owner = v_owner or f.owner is null)))
      or (r->>'recipe_id' is not null and not exists (select 1 from nutri.recipes f
        where f.id = (r->>'recipe_id')::uuid and f.owner = v_owner))
      or (p_resource = 'entries' and r->>'meal_label_id' is not null and not exists (select 1 from nutri.meal_labels f
        where f.id = (r->>'meal_label_id')::uuid and f.owner = v_owner))
    ) then
      raise exception 'Referenced record is unavailable' using errcode = '23503';
    end if;

    if p_kind in ('insert', 'upsert') then
      if p_kind = 'upsert' and (p_resource <> 'body_metrics' or p_on_conflict is distinct from 'owner,day') then
        raise exception 'Unsupported offline upsert' using errcode = '22023';
      end if;
      v_result := '[]';
      for v_row in select value from jsonb_array_elements(
        case when jsonb_typeof(p_body) = 'array' then p_body else jsonb_build_array(p_body) end
      ) loop
        if jsonb_typeof(v_row) is distinct from 'object' then
          raise exception 'Invalid offline row' using errcode = '22023';
        end if;
        if p_resource <> 'recipe_items' then v_row := v_row || jsonb_build_object('owner', v_owner); end if;
        if exists (select 1 from jsonb_object_keys(v_row) k where not k = any(v_allowed)) then
          raise exception 'Unsupported offline column' using errcode = '22023';
        end if;
        select string_agg(format('%I', k), ', ' order by k), string_agg(format('r.%I', k), ', ' order by k),
          string_agg(format('%1$I = excluded.%1$I', k), ', ' order by k) filter (where k not in ('id','owner','day','created_at'))
        into v_columns, v_values, v_updates from jsonb_object_keys(v_row) k;
        if p_kind = 'upsert' then
          v_upsert := ' on conflict (owner, day) do update set ' || coalesce(v_updates, 'day = excluded.day');
        end if;
        v_query := format('insert into nutri.%1$I as t (%2$s) select %3$s from jsonb_populate_record(null::nutri.%1$I, $1) r%4$s%5$s',
          p_resource, v_columns, v_values, v_upsert, v_returning);
        execute v_query into v_part using v_row;
        v_result := v_result || jsonb_build_array(v_part);
      end loop;
    elsif p_kind in ('update', 'delete') then
      if p_filter = '{}' or p_filter - 'owner' = '{}' then
        raise exception 'An offline update or delete requires a record filter' using errcode = '22023';
      end if;
      v_where := case when p_resource = 'recipe_items' then 'true' else 't.owner = $1' end;
      for v_filter in select key, value from jsonb_each_text(p_filter) loop
        if not v_filter.key = any(v_allowed) or v_filter.value is null then
          raise exception 'Unsupported offline filter column' using errcode = '22023';
        end if;
        if left(v_filter.value, 3) = 'eq.' then
          v_where := v_where || format(' and t.%I = %L', v_filter.key, substr(v_filter.value, 4));
        elsif v_filter.value in ('is.null', 'not.is.null') then
          v_where := v_where || format(' and t.%I is %snull', v_filter.key,
            case when v_filter.value = 'not.is.null' then 'not ' else '' end);
        elsif v_filter.value ~ '^in\.\([a-zA-Z0-9_,.-]+\)$' then
          select string_agg(quote_literal(value), ', ') into v_list
          from unnest(string_to_array(trim(trailing ')' from split_part(v_filter.value, '(', 2)), ',')) value;
          v_where := v_where || format(' and t.%I in (%s)', v_filter.key, v_list);
        else
          raise exception 'Unsupported offline filter' using errcode = '22023';
        end if;
      end loop;
      if jsonb_typeof(p_expected) = 'array' then
        v_expected_count := jsonb_array_length(p_expected);
        if v_expected_count = 0 or exists (select 1 from jsonb_array_elements(p_expected) r
          where jsonb_typeof(r) <> 'object' or r->>'id' is null) then
          raise exception 'A batch comparison requires the original record IDs' using errcode = '22023';
        end if;
        if exists (select 1 from jsonb_array_elements(p_expected) r, jsonb_object_keys(r) k where not k = any(v_allowed)) then
          raise exception 'Unsupported offline comparison column' using errcode = '22023';
        end if;
        v_where := v_where || format(' and exists (select 1 from jsonb_array_elements($3) r
          where not exists (select 1 from jsonb_each(to_jsonb(jsonb_populate_record(null::nutri.%I, r))) e
            where r ? e.key and to_jsonb(t)->e.key is distinct from e.value))', p_resource);
      elsif p_expected is not null then
        v_expected_count := 1;
        if exists (select 1 from jsonb_object_keys(p_expected) k where not k = any(v_allowed)) then
          raise exception 'Unsupported offline comparison column' using errcode = '22023';
        end if;
        v_where := v_where || format(' and not exists
          (select 1 from jsonb_each(to_jsonb(jsonb_populate_record(null::nutri.%I, $3))) e
            where $3 ? e.key and to_jsonb(t)->e.key is distinct from e.value)', p_resource);
      end if;
      if p_kind = 'update' then
        if jsonb_typeof(p_body) is distinct from 'object' or p_body = '{}' then
          raise exception 'Invalid offline update' using errcode = '22023';
        end if;
        if exists (select 1 from jsonb_object_keys(p_body) k where not k = any(v_allowed) or k in ('id','owner')) then
          raise exception 'Unsupported offline update column' using errcode = '22023';
        end if;
        select string_agg(format('%1$I = r.%1$I', k), ', ' order by k)
        into v_updates from jsonb_object_keys(p_body) k;
        v_query := format('update nutri.%1$I t set %2$s from jsonb_populate_record(null::nutri.%1$I, $2) r where %3$s%4$s',
          p_resource, v_updates, v_where, v_returning);
      else
        v_query := format('delete from nutri.%I t where %s%s', p_resource, v_where, v_returning);
      end if;
      execute 'with input_types as (select $1::uuid, $2::jsonb, $3::jsonb), written as (' || v_query
        || ') select coalesce(jsonb_agg(row), ''[]'') from written'
      into v_result using v_owner, p_body, p_expected;
      if (v_result = '[]' and not (p_kind = 'delete' and p_resource = 'entries' and p_expected is null))
        or (v_expected_count is not null and jsonb_array_length(v_result) <> v_expected_count) then
        raise exception 'Records changed after review or are unavailable' using errcode = 'PT409';
      end if;
    else
      raise exception 'Unsupported offline operation' using errcode = '22023';
    end if;
  end if;

  if p_kind = 'rpc' and p_resource in ('save_recipe_checked', 'restore_recipe') then
    v_snapshots := jsonb_build_object('recipe', nutri.recipe_edit_snapshot((v_result #>> '{}')::uuid));
  elsif p_resource = 'targets' or p_resource in ('save_target_phase_checked', 'save_target_override_checked',
    'save_targets_wizard', 'restore_target_override') then
    select jsonb_build_object('targets', coalesce(jsonb_agg(r), '[]')) into v_snapshots
    from jsonb_array_elements(nutri.target_edit_rows()) r
    where case p_resource
      when 'targets' then exists (select 1 from jsonb_array_elements(v_result) w where w->>'id' = r->>'id')
      when 'save_target_phase_checked' then r->>'valid_from' = p_body->>'p_new_valid_from' and r->>'dow' is not null
      when 'save_target_override_checked' then r->>'day' = p_body->'p_row'->>'day'
      when 'save_targets_wizard' then (r->>'valid_from' = p_body->>'p_valid_from' and r->>'dow' is not null)
        or exists (select 1 from jsonb_array_elements(p_body->'p_exceptions') e where e->>'day' = r->>'day')
      when 'restore_target_override' then r->>'id' = (p_body->>'p_snapshot')::jsonb->>'id'
    end;
  end if;

  v_result := jsonb_build_object('value', v_result, 'snapshots', v_snapshots);
  update nutri_sync.offline_mutation_receipts set result = v_result where owner = v_owner and id = p_id;
  return v_result;
end;
$$;

revoke all on function nutri.offline_mutation(uuid, text, text, jsonb, jsonb, jsonb, text) from public, anon;
grant execute on function nutri.offline_mutation(uuid, text, text, jsonb, jsonb, jsonb, text) to authenticated;
