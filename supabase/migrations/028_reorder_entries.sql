-- Apply one drag atomically. Retrying assigns the same positions; it never inserts entries.
create function nutri.reorder_entries(p_day date, p_changes jsonb)
returns void
language plpgsql security invoker set search_path = '' as $$
declare
  v_owner uuid := auth.uid();
begin
  if v_owner is null then
    raise exception 'Authentication required' using errcode = '28000';
  end if;
  if p_day is null or not isfinite(p_day) or jsonb_typeof(p_changes) is distinct from 'array' then
    raise exception 'Invalid entry positions' using errcode = '22023';
  end if;
  if exists (
    select 1
    from jsonb_to_recordset(p_changes) as c(id uuid, sort_order integer, meal_label_id uuid)
    where c.id is null or c.sort_order is null or c.sort_order < 0
      or (c.meal_label_id is not null and not exists (
        select 1 from nutri.meal_labels l
        where l.id = c.meal_label_id and l.owner = v_owner and l.archived_at is null
      ))
  ) or (
    select count(distinct c.id) <> count(*)
    from jsonb_to_recordset(p_changes) as c(id uuid)
  ) then
    raise exception 'Invalid entry positions or meal label' using errcode = '22023';
  end if;

  -- Concurrent moves for this owner and day serialize. A deleted row stays deleted.
  perform pg_advisory_xact_lock(hashtext(v_owner::text), p_day - date '2000-01-01');
  update nutri.entries e
  set sort_order = c.sort_order,
      meal_label_id = case when j.value ? 'meal_label_id' then c.meal_label_id else e.meal_label_id end
  from jsonb_array_elements(p_changes) as j(value)
  cross join lateral jsonb_to_record(j.value) as c(id uuid, sort_order integer, meal_label_id uuid)
  where e.id = c.id and e.owner = v_owner and e.day = p_day;
end;
$$;

revoke all on function nutri.reorder_entries(date, jsonb) from public, anon;
grant execute on function nutri.reorder_entries(date, jsonb) to authenticated;
