-- A stable token lets an edit replay after a lost response without overwriting a later edit.
alter table nutri.entries add column edit_revision uuid;

create or replace view nutri.entry_nutrients with (security_invoker = true) as
select
  e.id, e.owner, e.day, e.created_at, e.grams,
  e.food_id, e.recipe_id, e.meal_label_id,
  ml.name as meal,
  coalesce(f.name, r.name) as item,
  round(e.grams / 100 * coalesce(f.kcal, rp.kcal), 1)           as kcal,
  round(e.grams / 100 * coalesce(f.protein_g, rp.protein_g), 2) as protein_g,
  round(e.grams / 100 * coalesce(f.carbs_g, rp.carbs_g), 2)     as carbs_g,
  round(e.grams / 100 * coalesce(f.fat_g, rp.fat_g), 2)         as fat_g,
  nutri.jsonb_scale(jsonb_strip_nulls(coalesce(f.micros, rp.micros)), e.grams / 100) as micros,
  e.sort_order,
  f.brand as brand,
  case when e.food_id is not null
    then nutri.jsonb_known_intersection(null, f.micros)
    else coalesce(rp.micros_complete, '{}'::jsonb)
  end as micros_complete,
  e.edit_revision
from nutri.entries e
left join nutri.meal_labels ml on ml.id = e.meal_label_id
left join nutri.foods f on f.id = e.food_id
left join nutri.recipes r on r.id = e.recipe_id
left join nutri.recipe_per_100g rp on rp.recipe_id = e.recipe_id;

create function nutri.edit_entry(p_id uuid, p_edit_id uuid, p_expected jsonb, p_changes jsonb)
returns jsonb
language plpgsql security invoker set search_path = '' as $$
declare
  current_entry nutri.entries%rowtype;
  result jsonb;
begin
  if auth.uid() is null then
    raise exception 'Authentication required' using errcode = '28000';
  end if;
  if p_id is null or p_edit_id is null
     or jsonb_typeof(p_expected) is distinct from 'object'
     or jsonb_typeof(p_changes) is distinct from 'object'
     or p_changes = '{}'::jsonb
     or (p_changes - array['grams', 'meal_label_id']) <> '{}'::jsonb
     or (p_changes ? 'grams' and jsonb_typeof(p_changes->'grams') is distinct from 'number')
     or (p_changes ? 'meal_label_id' and jsonb_typeof(p_changes->'meal_label_id') not in ('string', 'null')) then
    raise exception 'Invalid entry edit' using errcode = '22023';
  end if;

  select * into current_entry from nutri.entries
  where id = p_id and owner = auth.uid() for update;
  if not found then
    raise exception 'Entry no longer available' using errcode = 'PT409';
  end if;
  if current_entry.edit_revision is distinct from p_edit_id then
    if current_entry.edit_revision is distinct from (p_expected->>'edit_revision')::uuid
       or (p_changes ? 'grams' and current_entry.grams is distinct from (p_expected->>'grams')::numeric)
       or (p_changes ? 'meal_label_id' and current_entry.meal_label_id is distinct from (p_expected->>'meal_label_id')::uuid) then
      raise exception 'Entry changed while being edited' using errcode = 'PT409';
    end if;
    if p_changes->>'meal_label_id' is not null and not exists (
      select 1 from nutri.meal_labels where id = (p_changes->>'meal_label_id')::uuid
        and owner = auth.uid() and archived_at is null
    ) then
      raise exception 'Invalid or archived meal label' using errcode = '22023';
    end if;
    update nutri.entries
    set grams = case when p_changes ? 'grams' then (p_changes->>'grams')::numeric else grams end,
        meal_label_id = case when p_changes ? 'meal_label_id' then (p_changes->>'meal_label_id')::uuid else meal_label_id end,
        edit_revision = p_edit_id
    where id = p_id and owner = auth.uid();
  end if;

  select to_jsonb(n) into result from nutri.entry_nutrients n where n.id = p_id;
  return result;
end;
$$;

revoke all on function nutri.edit_entry(uuid, uuid, jsonb, jsonb) from public, anon;
grant execute on function nutri.edit_entry(uuid, uuid, jsonb, jsonb) to authenticated;
