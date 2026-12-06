-- Exercise a retry, a removed entry and a rejected batch with an isolated owner.
begin;
select set_config('request.jwt.claim.sub', gen_random_uuid()::text, true);
insert into auth.users (id) values (auth.uid());
set local role authenticated;

do $$
declare
  day date := date '2099-01-10';
  food uuid;
  breakfast uuid;
  dinner uuid;
  entry uuid;
  neighbor uuid;
  original_time timestamptz;
  changes jsonb;
begin
  insert into nutri.foods (name) values ('QA reorder') returning id into food;
  insert into nutri.meal_labels (name) values ('QA breakfast') returning id into breakfast;
  insert into nutri.meal_labels (name) values ('QA dinner') returning id into dinner;
  insert into nutri.entries (day, food_id, grams, meal_label_id, sort_order) values (day, food, 137.4, breakfast, 0)
    returning id, created_at into entry, original_time;
  insert into nutri.entries (day, food_id, grams, meal_label_id, sort_order) values (day, food, 100, dinner, 0)
    returning id into neighbor;
  changes := jsonb_build_array(jsonb_build_object('id', entry, 'meal_label_id', dinner, 'sort_order', 0),
                               jsonb_build_object('id', neighbor, 'sort_order', 1));
  perform nutri.reorder_entries(day, changes);
  perform nutri.reorder_entries(day, changes);
  if not exists (select from nutri.entries e where e.id = entry and e.meal_label_id = dinner and e.sort_order = 0
                 and e.grams = 137.4 and e.food_id = food and e.created_at = original_time)
     or not exists (select from nutri.entries e where e.id = neighbor and e.meal_label_id = dinner and e.sort_order = 1)
     or (select count(*) from nutri.entries where owner = auth.uid()) <> 2 then
    raise exception 'Retry changed the number of entries, their order or intake data';
  end if;

  begin
    perform nutri.reorder_entries(day, jsonb_build_array(jsonb_build_object('id', entry, 'sort_order', 9),
                                  jsonb_build_object('id', neighbor, 'sort_order', -1)));
    raise exception 'Invalid batch accepted';
  exception when sqlstate '22023' then null;
  end;
  if (select sort_order from nutri.entries where id = entry) <> 0 then
    raise exception 'The first change of a rejected batch was applied';
  end if;

  delete from nutri.entries where id = neighbor;
  perform nutri.reorder_entries(day, changes);
  perform nutri.reorder_entries(day, jsonb_build_array(jsonb_build_object('id', entry, 'sort_order', 0, 'meal_label_id', null)));
  if exists (select from nutri.entries where id = neighbor)
     or not exists (select from nutri.entries where id = entry and meal_label_id is null and grams = 137.4) then
    raise exception 'Retry recreated a deleted entry or failed to clear a meal label';
  end if;
end $$;

rollback;
