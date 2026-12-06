-- Existing RPC signatures remain available to clients released before this migration.
create function nutri.recipe_edit_snapshot(p_recipe_id uuid)
returns jsonb
language sql stable security invoker set search_path = '' as $$
  select jsonb_build_object(
    'recipe', to_jsonb(r),
    'items', coalesce(jsonb_agg(to_jsonb(i) || jsonb_build_object(
      'foods', jsonb_build_object('id', f.id, 'name', f.name, 'brand', f.brand,
        'kcal', f.kcal, 'protein_g', f.protein_g, 'carbs_g', f.carbs_g, 'fat_g', f.fat_g,
        'micros', f.micros, 'density_g_ml', f.density_g_ml, 'portions', f.portions, 'source', f.source)
    ) order by i.food_id) filter (where i.food_id is not null), '[]'::jsonb),
    'revision', encode(sha256(convert_to((to_jsonb(r) || jsonb_build_object(
      'items', coalesce(jsonb_agg(to_jsonb(i) order by i.food_id)
        filter (where i.food_id is not null), '[]'::jsonb)))::text, 'UTF8')), 'hex')
  )
  from nutri.recipes r
  left join nutri.recipe_items i on i.recipe_id = r.id
  left join nutri.foods f on f.id = i.food_id
  where r.id = p_recipe_id and r.owner = (select auth.uid())
  group by r.id;
$$;

create function nutri.save_recipe_checked(
  p_recipe_id uuid, p_name text, p_cooked_weight_g numeric,
  p_portions jsonb, p_source text, p_items jsonb, p_expected text,
  p_new_foods jsonb default '[]'::jsonb, p_creation_id uuid default null
) returns uuid
language plpgsql security invoker set search_path = '' as $$
declare
  v_owner uuid := (select auth.uid());
  v_id uuid := p_recipe_id;
  v_recipe nutri.recipes;
begin
  if v_owner is null then raise exception 'Authentication required' using errcode = '28000'; end if;
  if p_recipe_id is not null then
    -- The parent lock also serializes the legacy recipe RPC and ingredient inserts.
    perform 1 from nutri.recipes where id = p_recipe_id and owner = (select auth.uid()) for update;
    if not found then raise exception 'Recipe changed after review' using errcode = 'PT409'; end if;
    perform 1 from nutri.recipe_items where recipe_id = p_recipe_id order by food_id for update;
    if p_expected is null or p_expected is distinct from (nutri.recipe_edit_snapshot(p_recipe_id)->>'revision') then
      raise exception 'Recipe changed after review' using errcode = 'PT409';
    end if;
  elsif p_creation_id is not null then
    insert into nutri.recipes (id, owner, name)
    values (p_creation_id, v_owner, p_name)
    on conflict (id) do nothing returning id into v_id;
    if v_id is null then
      -- Retrying a create after losing the response returns the original ID.
      select * into v_recipe from nutri.recipes where id = p_creation_id and owner = v_owner for update;
      if not found or row(v_recipe.name, v_recipe.cooked_weight_g, v_recipe.portions, v_recipe.source)
         is distinct from row(btrim(p_name), p_cooked_weight_g, p_portions, p_source)
         or exists (
           (select i.food_id, i.grams from nutri.recipe_items i where i.recipe_id = p_creation_id
            except all select i.food_id, i.grams from jsonb_to_recordset(p_items) as i(food_id uuid, grams numeric))
           union all
           (select i.food_id, i.grams from jsonb_to_recordset(p_items) as i(food_id uuid, grams numeric)
            except all select i.food_id, i.grams from nutri.recipe_items i where i.recipe_id = p_creation_id)
         ) or exists (
           select 1 from jsonb_to_recordset(p_new_foods) as f(id uuid, name text, brand text, kcal numeric,
             protein_g numeric, carbs_g numeric, fat_g numeric, micros jsonb, portions jsonb, source text, density_g_ml numeric)
           left join nutri.foods current on current.id = f.id and current.owner = v_owner
           where current.id is null or
             row(current.name, current.brand, current.kcal, current.protein_g, current.carbs_g, current.fat_g,
                 current.micros, current.portions, current.source, current.density_g_ml)
             is distinct from row(btrim(f.name), f.brand, f.kcal, f.protein_g, f.carbs_g, f.fat_g,
                 coalesce(f.micros, '{}'::jsonb), coalesce(f.portions, '[]'::jsonb), f.source, f.density_g_ml)
         ) then raise exception 'Recipe changed after review' using errcode = 'PT409'; end if;
      return p_creation_id;
    end if;
  end if;
  if jsonb_typeof(p_new_foods) is distinct from 'array' or exists (
    select 1 from jsonb_to_recordset(p_new_foods) as f(id uuid, name text, kcal numeric,
      protein_g numeric, carbs_g numeric, fat_g numeric, micros jsonb, portions jsonb, density_g_ml numeric)
    where nullif(btrim(f.name), '') is null or array_position(array[f.kcal, f.protein_g, f.carbs_g, f.fat_g], null) is not null
       or exists (select 1 from unnest(array[f.kcal, f.protein_g, f.carbs_g, f.fat_g, f.density_g_ml]) v
                  where v < 0 or v >= 'Infinity'::numeric)
       or coalesce(jsonb_typeof(f.micros), 'object') <> 'object' or coalesce(jsonb_typeof(f.portions), 'array') <> 'array'
       or not exists (select 1 from jsonb_to_recordset(p_items) as i(food_id uuid) where i.food_id = f.id)
  ) then raise exception 'Invalid new recipe food' using errcode = '22023'; end if;
  insert into nutri.foods (id, owner, name, brand, kcal, protein_g, carbs_g, fat_g, micros, portions, source, density_g_ml)
  select f.id, v_owner, btrim(f.name), f.brand, f.kcal, f.protein_g, f.carbs_g, f.fat_g,
    coalesce(f.micros, '{}'::jsonb), coalesce(f.portions, '[]'::jsonb), f.source, f.density_g_ml
  from jsonb_to_recordset(p_new_foods) as f(id uuid, name text, brand text, kcal numeric, protein_g numeric,
    carbs_g numeric, fat_g numeric, micros jsonb, portions jsonb, source text, density_g_ml numeric);
  return nutri.save_recipe_atomic(v_id, p_name, p_cooked_weight_g, p_portions, p_source, p_items);
exception
  when deadlock_detected or serialization_failure then
    raise exception 'Recipe changed after review' using errcode = 'PT409';
end;
$$;

-- Validate future edits while leaving previously recorded rows intact.
create function nutri.validate_target_write()
returns trigger
language plpgsql security invoker set search_path = '' as $$
begin
  if new.day is not null and num_nonnulls(new.kcal, new.protein_g, new.carbs_g, new.fat_g) = 0
     and new.micros = '{}'::jsonb and new.bounds = '{}'::jsonb then
    raise exception 'A date override needs a nutrient value or bound' using errcode = 'PT422';
  end if;
  if tg_op = 'UPDATE' and
     row(new.day, new.kcal, new.protein_g, new.carbs_g, new.fat_g, new.micros, new.bounds)
     is not distinct from row(old.day, old.kcal, old.protein_g, old.carbs_g, old.fat_g, old.micros, old.bounds)
  then return new; end if;

  if exists (select 1 from unnest(array[new.kcal, new.protein_g, new.carbs_g, new.fat_g]) v
             where v < 0 or v >= 'Infinity'::numeric)
     or jsonb_typeof(new.micros) <> 'object' or jsonb_typeof(new.bounds) <> 'object' then
    raise exception 'Invalid target values' using errcode = '22023';
  end if;
  if exists (select 1 from jsonb_each(new.micros) as m(key, value)
             where jsonb_typeof(m.value) <> 'number' or m.value < '0'::jsonb)
     or exists (select 1 from jsonb_each(new.bounds) as b(key, value)
                where jsonb_typeof(b.value) <> 'object' or b.value = '{}'::jsonb
                   or (b.value - 'min' - 'max') <> '{}'::jsonb
                   or exists (select 1 from jsonb_each(case when jsonb_typeof(b.value) = 'object'
                                                           then b.value else '{}'::jsonb end) x
                              where jsonb_typeof(x.value) <> 'number' or x.value < '0'::jsonb)) then
    raise exception 'Invalid target values' using errcode = '22023';
  end if;
  return new;
end;
$$;

create trigger validate_target_write
before insert or update on nutri.targets
for each row execute function nutri.validate_target_write();

-- Return API-safe opaque revisions alongside values, including legacy decimals
-- that cannot round-trip through JavaScript or Swift floating-point numbers.
create function nutri.target_edit_rows()
returns jsonb
language sql stable security invoker set search_path = '' as $$
  select coalesce(jsonb_agg(to_jsonb(t) || jsonb_build_object('_revision',
    encode(sha256(convert_to(to_jsonb(t)::text, 'UTF8')), 'hex'))
    order by t.valid_from desc, t.dow), '[]'::jsonb)
  from nutri.targets t
  where t.owner = (select auth.uid());
$$;

-- Compare the rows shown in the editor, not a fresh client-side read at Save.
-- Missing origin uses an insert; a concurrent claim on any weekday aborts the batch.
create function nutri.save_target_phase_checked(
  p_old_valid_from date, p_new_valid_from date, p_rows jsonb, p_expected jsonb
) returns void
language plpgsql security invoker set search_path = '' as $$
declare
  v_owner uuid := (select auth.uid());
  v_ids uuid[];
  v_current jsonb;
  v_count integer;
begin
  if v_owner is null then raise exception 'Authentication required' using errcode = '28000'; end if;
  if p_new_valid_from is null or not isfinite(p_new_valid_from)
     or jsonb_typeof(p_rows) is distinct from 'array' or jsonb_typeof(p_expected) is distinct from 'array'
  then raise exception 'Invalid phase payload' using errcode = '22023'; end if;
  if jsonb_array_length(p_rows) <> 7 or (
    select count(distinct r.dow) from jsonb_populate_recordset(null::nutri.targets, p_rows) r
    where r.dow between 0 and 6 and r.day is null and r.owner = v_owner and r.valid_from = p_new_valid_from
  ) <> 7 then raise exception 'A phase needs seven weekdays' using errcode = '22023'; end if;

  select coalesce(array_agg(t.id), '{}'::uuid[]), coalesce(jsonb_agg(t.revision order by t.revision), '[]'::jsonb)
  into v_ids, v_current
  from (select id, encode(sha256(convert_to(to_jsonb(r)::text, 'UTF8')), 'hex') as revision
        from nutri.targets r where owner = v_owner and valid_from = p_old_valid_from
        and dow is not null order by id for update) t;
  if v_current is distinct from (
    select coalesce(jsonb_agg(r order by r), '[]'::jsonb) from jsonb_array_elements_text(p_expected) r
  ) or (p_old_valid_from is not null and cardinality(v_ids) = 0) then
    raise exception 'Targets changed after review' using errcode = 'PT409';
  end if;

  if p_old_valid_from <> p_new_valid_from then
    delete from nutri.targets where owner = v_owner and id = any(v_ids);
    v_ids := '{}'::uuid[];
  end if;
  insert into nutri.targets as t (owner, dow, valid_from, label, description, goal,
    rules, kcal, protein_g, carbs_g, fat_g, micros, bounds)
  select v_owner, r.dow, p_new_valid_from, r.label, r.description, r.goal,
    coalesce(r.rules, '{}'::jsonb), r.kcal, r.protein_g, r.carbs_g, r.fat_g,
    coalesce(r.micros, '{}'::jsonb), coalesce(r.bounds, '{}'::jsonb)
  from jsonb_populate_recordset(null::nutri.targets, p_rows) r
  order by r.dow
  on conflict (owner, dow, valid_from) do update set
    label = excluded.label, description = excluded.description, goal = excluded.goal,
    rules = excluded.rules, kcal = excluded.kcal, protein_g = excluded.protein_g,
    carbs_g = excluded.carbs_g, fat_g = excluded.fat_g, micros = excluded.micros, bounds = excluded.bounds
  where t.id = any(v_ids);
  get diagnostics v_count = row_count;
  if v_count <> 7 then raise exception 'Phase date already exists' using errcode = '23505'; end if;
exception
  when deadlock_detected or serialization_failure then
    raise exception 'Targets changed after review' using errcode = 'PT409';
end;
$$;

create function nutri.save_target_override_checked(p_row jsonb, p_expected jsonb)
returns void
language plpgsql security invoker set search_path = '' as $$
declare
  v_owner uuid := (select auth.uid());
  v_target nutri.targets := jsonb_populate_record(null::nutri.targets, p_row);
  v_current text;
begin
  if v_owner is null then raise exception 'Authentication required' using errcode = '28000'; end if;
  if v_target.day is null or not isfinite(v_target.day) then
    raise exception 'Invalid override date' using errcode = '22023';
  end if;
  if p_expected is null then
    insert into nutri.targets (owner, day, label, kcal, protein_g, carbs_g, fat_g, micros, bounds)
    values (v_owner, v_target.day, v_target.label, v_target.kcal, v_target.protein_g, v_target.carbs_g, v_target.fat_g,
      coalesce(v_target.micros, '{}'::jsonb), coalesce(v_target.bounds, '{}'::jsonb));
  else
    select encode(sha256(convert_to(to_jsonb(t)::text, 'UTF8')), 'hex') into v_current from nutri.targets t
    where t.owner = v_owner and t.day is not null and t.id = (p_expected->>'id')::uuid for update;
    if v_current is null or v_current is distinct from (p_expected->>'_revision') then
      raise exception 'Targets changed after review' using errcode = 'PT409';
    end if;
    update nutri.targets t set day = v_target.day, label = v_target.label, kcal = v_target.kcal,
      protein_g = v_target.protein_g, carbs_g = v_target.carbs_g, fat_g = v_target.fat_g,
      micros = coalesce(v_target.micros, '{}'::jsonb), bounds = coalesce(v_target.bounds, '{}'::jsonb)
    where t.owner = v_owner and t.id = (p_expected->>'id')::uuid;
  end if;
exception
  when deadlock_detected or serialization_failure then
    raise exception 'Targets changed after review' using errcode = 'PT409';
end;
$$;

revoke all on function nutri.validate_target_write() from public, anon, authenticated;
revoke all on function nutri.target_edit_rows(), nutri.recipe_edit_snapshot(uuid),
  nutri.save_recipe_checked(uuid,text,numeric,jsonb,text,jsonb,text,jsonb,uuid),
  nutri.save_target_phase_checked(date,date,jsonb,jsonb),
  nutri.save_target_override_checked(jsonb,jsonb) from public, anon;
grant execute on function nutri.target_edit_rows(), nutri.recipe_edit_snapshot(uuid),
  nutri.save_recipe_checked(uuid,text,numeric,jsonb,text,jsonb,text,jsonb,uuid),
  nutri.save_target_phase_checked(date,date,jsonb,jsonb),
  nutri.save_target_override_checked(jsonb,jsonb) to authenticated;

create function nutri.delete_recipe_with_snapshot(p_recipe_id uuid)
returns jsonb
language plpgsql security invoker set search_path = '' as $$
declare
  v_snapshot jsonb;
begin
  perform 1 from nutri.recipes where id = p_recipe_id and owner = (select auth.uid()) for update;
  if not found then raise exception 'Recipe unavailable' using errcode = 'PT409'; end if;
  perform 1 from nutri.recipe_items where recipe_id = p_recipe_id order by food_id for update;
  v_snapshot := nutri.recipe_edit_snapshot(p_recipe_id);
  delete from nutri.recipes where id = p_recipe_id and owner = (select auth.uid());
  return v_snapshot || jsonb_build_object('undo', v_snapshot::text);
end;
$$;

create function nutri.restore_recipe(p_snapshot text)
returns uuid
language plpgsql security invoker set search_path = '' as $$
declare
  v_owner uuid := (select auth.uid());
  v_snapshot jsonb := p_snapshot::jsonb;
  v_items jsonb := v_snapshot->'items';
  v_recipe nutri.recipes := jsonb_populate_record(null::nutri.recipes, v_snapshot->'recipe');
begin
  if v_owner is null or v_recipe.owner is distinct from v_owner then
    raise exception 'Recipe unavailable' using errcode = '42501';
  end if;
  if v_recipe.id is null or jsonb_typeof(v_items) is distinct from 'array' then
    raise exception 'Invalid recipe snapshot' using errcode = '22023';
  end if;
  insert into nutri.recipes select v_recipe.*;
  if exists (
    select 1 from jsonb_to_recordset(v_items) as i(food_id uuid, grams numeric)
    left join nutri.foods f on f.id = i.food_id and (f.owner = v_owner or f.owner is null)
    where f.id is null
  ) then raise exception 'Ingredient unavailable' using errcode = '42501'; end if;
  insert into nutri.recipe_items (recipe_id, food_id, grams)
  select v_recipe.id, i.food_id, i.grams
  from jsonb_to_recordset(v_items) as i(food_id uuid, grams numeric);
  return v_recipe.id;
end;
$$;

revoke all on function nutri.delete_recipe_with_snapshot(uuid), nutri.restore_recipe(text) from public, anon;
grant execute on function nutri.delete_recipe_with_snapshot(uuid), nutri.restore_recipe(text) to authenticated;

-- Undo carries the original database representation as text, preserving numeric precision.
create function nutri.delete_target_override(p_id uuid)
returns text
language sql security invoker set search_path = '' as $$
  delete from nutri.targets t where t.owner = (select auth.uid()) and t.id = p_id and t.day is not null
  returning to_jsonb(t)::text;
$$;

create function nutri.restore_target_override(p_snapshot text)
returns void
language plpgsql security invoker set search_path = '' as $$
declare
  v_row nutri.targets := jsonb_populate_record(null::nutri.targets, p_snapshot::jsonb);
begin
  if (select auth.uid()) is null or v_row.owner is distinct from (select auth.uid()) or v_row.day is null then
    raise exception 'Date override unavailable' using errcode = '42501';
  end if;
  insert into nutri.targets select v_row.*;
end;
$$;

revoke all on function nutri.delete_target_override(uuid), nutri.restore_target_override(text) from public, anon;
grant execute on function nutri.delete_target_override(uuid), nutri.restore_target_override(text) to authenticated;
