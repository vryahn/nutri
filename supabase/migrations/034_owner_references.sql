-- Keep existing USING clauses. A diary row or ingredient may use a shared
-- food, but the recipe and meal label must belong to the signed-in account.
alter policy entries_own on nutri.entries with check (
  owner = (select auth.uid())
  and (food_id is null or exists (
    select 1 from nutri.foods f where f.id = entries.food_id
    and (f.owner is null or f.owner = entries.owner)))
  and (recipe_id is null or exists (
    select 1 from nutri.recipes r where r.id = entries.recipe_id and r.owner = entries.owner))
  and (meal_label_id is null or exists (
    select 1 from nutri.meal_labels l where l.id = entries.meal_label_id and l.owner = entries.owner))
);

alter policy ritems_ins on nutri.recipe_items with check (
  exists (select 1 from nutri.recipes r where r.id = recipe_items.recipe_id and r.owner = (select auth.uid()))
  and exists (select 1 from nutri.foods f where f.id = recipe_items.food_id
    and (f.owner is null or f.owner = (select auth.uid())))
);

alter policy ritems_upd on nutri.recipe_items with check (
  exists (select 1 from nutri.recipes r where r.id = recipe_items.recipe_id and r.owner = (select auth.uid()))
  and exists (select 1 from nutri.foods f where f.id = recipe_items.food_id
    and (f.owner is null or f.owner = (select auth.uid())))
);
