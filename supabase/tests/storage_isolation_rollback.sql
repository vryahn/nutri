-- Disposable PostgreSQL only. Storage policies on a local metadata table.
begin;
set local role authenticated;
do $$
declare
  a constant text := '03400000-0000-4000-8000-000000000001';
  b constant text := '03400000-0000-4000-8000-000000000002';
  k text;
begin
  perform set_config('request.jwt.claims','{"is_anonymous":false}',true);
  foreach k in array array[a,b] loop
    perform set_config('request.jwt.claim.sub',k,true);
    insert into storage.objects(bucket_id,name) values ('body-photos',k || '/qa.jpg');
    if (select count(*) from storage.objects where bucket_id='body-photos') <> 1 then
      raise exception 'Expected only own photo';
    end if;
  end loop;
  delete from storage.objects where bucket_id='body-photos' and name=a || '/qa.jpg';
  if found then raise exception 'Foreign delete accepted'; end if;
  begin
    insert into storage.objects(bucket_id,name) values ('body-photos',a || '/qa2.jpg');
    raise exception 'Foreign photo accepted';
  exception when insufficient_privilege then null;
  end;
  perform set_config('request.jwt.claims','{"is_anonymous":true}',true);
  begin
    insert into storage.objects(bucket_id,name) values ('body-photos',b || '/demo.jpg');
    raise exception 'Anonymous upload accepted';
  exception when insufficient_privilege then null;
  end;
end $$;
rollback;
