-- Validate any supplied phase end without changing existing account rows.
alter table nutri.targets add constraint target_phase_valid_until check (
  not (rules ? 'valid_until') or (
    dow is not null and valid_from is not null
    and jsonb_typeof(rules->'valid_until') = 'string'
    and rules->>'valid_until' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
    and pg_input_is_valid(rules->>'valid_until', 'date')
    and rules->>'valid_until' >= to_char(valid_from, 'YYYY-MM-DD')
  )
) not valid;

-- Add the write guard after resolving the override/phase, before locking and updating
-- its rows. Keep the RPC's authorization, idempotent receipts and other actions.
do $migration$
declare
  definition text := pg_get_functiondef('nutri.mcp_write(text,jsonb,uuid)'::regprocedure);
  anchor constant text := $old$      else
        if v_target.day is null and v_target.valid_from < v_target.current_phase then
          raise exception 'La fase que aplica al % ya terminó (aplica desde %); solo se editan la fase vigente, las programadas y los días específicos.',
            v_day, v_target.valid_from using errcode = 'PT409';
        end if;

        -- Match the editor's lock order and patch each row against its own bounds.$old$;
  replacement constant text := $new$      else
        if v_target.day is null
           and jsonb_typeof(v_target.rules->'valid_until') = 'string'
           and v_target.rules->>'valid_until' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
           and pg_input_is_valid(v_target.rules->>'valid_until', 'date')
           and v_target.rules->>'valid_until' < to_char(v_day, 'YYYY-MM-DD') then
          raise exception 'Referencia vencida. Último día de vigencia %.', v_target.rules->>'valid_until' using errcode = 'PT409';
        end if;
        if v_target.day is null and v_target.valid_from < v_target.current_phase then
          raise exception 'La fase que aplica al % ya terminó (aplica desde %); solo se editan la fase vigente, las programadas y los días específicos.',
            v_day, v_target.valid_from using errcode = 'PT409';
        end if;

        -- Match the editor's lock order and patch each row against its own bounds.$new$;
begin
  if length(definition) - length(replace(definition, anchor, '')) <> length(anchor) then
    raise exception 'Unexpected mcp_write definition for target expiry';
  end if;
  execute replace(definition, anchor, replacement);
end;
$migration$;

-- Replacing the same phase in the wizard retains its existing end date.
-- The phase editor owns adding and removing the date.
do $migration$
declare
  definition text := pg_get_functiondef('nutri.save_targets_wizard(date,jsonb,jsonb,jsonb,boolean)'::regprocedure);
  anchor constant text := $old$      rules = case when r.dow is null then t.rules else coalesce(r.rules, '{}'::jsonb) end$old$;
  replacement constant text := $new$      rules = case
        when r.dow is null then t.rules
        when t.rules ? 'valid_until' then coalesce(r.rules, '{}'::jsonb) || jsonb_build_object('valid_until', t.rules->'valid_until')
        else coalesce(r.rules, '{}'::jsonb)
      end$new$;
begin
  if length(definition) - length(replace(definition, anchor, '')) <> length(anchor) then
    raise exception 'Unexpected save_targets_wizard definition for target expiry';
  end if;
  execute replace(definition, anchor, replacement);
end;
$migration$;
