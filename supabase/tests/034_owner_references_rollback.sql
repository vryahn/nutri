-- Run with synthetic users in disposable PostgreSQL. Never uses personal accounts.
begin;
insert into auth.users(id) values ('03400000-0000-4000-8000-000000000001'), ('03400000-0000-4000-8000-000000000002');
insert into nutri.foods(id, owner, name, kcal) values ('03400000-0000-4000-8000-000000000003', null, 'Base', 100);
set local role authenticated;
do $$
declare
  a constant uuid := '03400000-0000-4000-8000-000000000001';
  b constant uuid := '03400000-0000-4000-8000-000000000002';
  shared_food constant uuid := '03400000-0000-4000-8000-000000000003';
  mine uuid; theirs uuid; recipe uuid; other_recipe uuid; label uuid; other_label uuid; entry uuid;
  action text;
begin
  perform set_config('request.jwt.claim.sub', b::text, true);
  insert into nutri.foods(name,kcal) values ('Other', 5) returning id into theirs;
  insert into nutri.recipes(name,cooked_weight_g) values ('Other', 100) returning id into other_recipe;
  insert into nutri.meal_labels(name) values ('Other') returning id into other_label;

  perform set_config('request.jwt.claim.sub', a::text, true);
  insert into nutri.foods(name,kcal) values ('Mine', 5) returning id into mine;
  insert into nutri.recipes(name,cooked_weight_g) values ('Mine', 100) returning id into recipe;
  insert into nutri.meal_labels(name) values ('Mine') returning id into label;
  insert into nutri.recipe_items(recipe_id, food_id, grams) values (recipe, mine, 50), (recipe, shared_food, 50);
  insert into nutri.entries(food_id, meal_label_id, grams) values (mine, label, 50) returning id into entry;
  insert into nutri.entries(food_id, grams) values (shared_food, 25);
  insert into nutri.entries(recipe_id, grams) values (recipe, 50);
  update nutri.entries set grams = 100 where id = entry;
  if not found then raise exception 'Own row was inaccessible'; end if;

  foreach action in array array[
    'insert into nutri.entries(food_id,grams) values ($1,50)',
    'insert into nutri.entries(recipe_id,grams) values ($2,50)',
    'insert into nutri.entries(food_id,meal_label_id,grams) values ($4,$3,50)',
    'update nutri.entries set food_id=$1 where id=$5',
    'update nutri.entries set recipe_id=$2,food_id=null where id=$5',
    'update nutri.entries set meal_label_id=$3 where id=$5',
    'insert into nutri.recipe_items(recipe_id,food_id,grams) values ($6,$1,50)',
    'insert into nutri.recipe_items(recipe_id,food_id,grams) values ($2,$4,50)',
    'update nutri.recipe_items set food_id=$1 where recipe_id=$6 and food_id=$4',
    'update nutri.recipe_items set recipe_id=$2 where recipe_id=$6 and food_id=$4'
  ] loop
    begin
      execute action using theirs, other_recipe, other_label, mine, entry, recipe;
      raise exception 'Invalid reference accepted: %', action;
    exception when insufficient_privilege then null;
    end;
  end loop;
end $$;
rollback;
