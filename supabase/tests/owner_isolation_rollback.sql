-- S-01. Ephemeral identities and known foreign rows, no personal sessions.
begin;
insert into auth.users(id, is_anonymous) values
  ('00000000-0000-4000-8000-000000000a01', false),
  ('00000000-0000-4000-8000-000000000b01', true);
set local role authenticated;
do $$
declare
  owners uuid[] := array['00000000-0000-4000-8000-000000000a01','00000000-0000-4000-8000-000000000b01']::uuid[];
  who uuid;
  other uuid;
  food uuid;
  rel text;
  visible integer;
begin
  foreach who in array owners loop
    perform set_config('request.jwt.claim.sub', who::text, true);
    insert into nutri.foods(name, kcal) values ('QA-Isolation', 100) returning id into food;
    insert into nutri.entries(food_id, grams) values (food, 150);
    insert into nutri.targets(day, kcal) values ('2099-02-10', 1800);
    insert into nutri.body_metrics(day, metrics) values ('2099-02-10', '{"peso_kg":70}');
    insert into nutri.prefs(data) values ('{"lang":"es"}') on conflict(owner) do nothing;
  end loop;
  foreach who in array owners loop
    perform set_config('request.jwt.claim.sub', who::text, true);
    other := case when who = owners[1] then owners[2] else owners[1] end;
    foreach rel in array array['entries','foods','targets','body_metrics','prefs'] loop
      execute format('select count(*) from nutri.%I where owner = $1', rel) into visible using who;
      if visible <> 1 then raise exception 'Missing positive control for %', rel; end if;
      execute format('select count(*) from nutri.%I where owner = $1', rel) into visible using other;
      if visible <> 0 then raise exception 'Foreign read on %', rel; end if;
      execute format('update nutri.%I set owner = $1 where owner = $2', rel) using who, other;
      get diagnostics visible = row_count;
      if visible <> 0 then raise exception 'Foreign write on %', rel; end if;
    end loop;
    if (select sum(kcal) from nutri.entry_nutrients) is distinct from 150::numeric then
      raise exception 'Incorrect owner or portion in the diary';
    end if;
  end loop;
end $$;
select 'two owners, five private tables, diary' as passed;
rollback;
