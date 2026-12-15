-- Check the constraints and actual read visibility in the restored subset.
-- Explicit local grants let us test the dumped policies independently of Supabase.
GRANT USAGE ON SCHEMA nutri, nutri_sync, auth TO authenticated;
GRANT SELECT ON ALL TABLES IN SCHEMA nutri, nutri_sync TO authenticated;

DO $$
DECLARE
  table_name regclass;
  viewer uuid;
  row_filter text;
  expected bigint;
  visible bigint;
  allowed bigint;
  tables regclass[] := ARRAY[
    'nutri.body_metrics', 'nutri.entries', 'nutri.foods', 'nutri.meal_labels',
    'nutri.prefs', 'nutri.recipe_items', 'nutri.recipes', 'nutri.targets',
    'nutri_sync.offline_mutation_receipts'
  ]::regclass[];
BEGIN
  ALTER TABLE auth.sessions ADD FOREIGN KEY (user_id) REFERENCES auth.users (id);

  IF NOT EXISTS (SELECT FROM storage.buckets WHERE id = 'body-photos' AND NOT public) THEN
    RAISE EXCEPTION 'Private body-photos bucket is missing';
  END IF;
  IF EXISTS (
    SELECT FROM (
      SELECT owner, jsonb_array_elements_text(photo_paths) AS path FROM nutri.body_metrics
      UNION ALL
      SELECT owner, data #>> '{profile,avatar_path}' FROM nutri.prefs
      WHERE data #>> '{profile,avatar_path}' IS NOT NULL
    ) AS ref
    WHERE split_part(ref.path, '/', 1) IS DISTINCT FROM ref.owner::text
      OR NOT EXISTS (
        SELECT FROM storage.objects obj WHERE obj.bucket_id = 'body-photos' AND obj.name = ref.path
      )
  ) THEN
    RAISE EXCEPTION 'Missing or mismatched photo reference';
  END IF;

  IF EXISTS (
    SELECT FROM nutri.entries e
    LEFT JOIN nutri.foods f ON f.id = e.food_id
    LEFT JOIN nutri.recipes r ON r.id = e.recipe_id
    LEFT JOIN nutri.meal_labels l ON l.id = e.meal_label_id
    WHERE (e.food_id IS NOT NULL AND (f.id IS NULL OR (f.owner IS NOT NULL AND f.owner <> e.owner)))
      OR (e.recipe_id IS NOT NULL AND r.owner IS DISTINCT FROM e.owner)
      OR (e.meal_label_id IS NOT NULL AND l.owner IS DISTINCT FROM e.owner)
  ) OR EXISTS (
    SELECT FROM nutri.recipe_items i
    LEFT JOIN nutri.recipes r ON r.id = i.recipe_id
    LEFT JOIN nutri.foods f ON f.id = i.food_id
    WHERE r.id IS NULL OR f.id IS NULL OR (f.owner IS NOT NULL AND f.owner <> r.owner)
  ) THEN
    RAISE EXCEPTION 'Missing or mismatched entry, ingredient or label reference';
  END IF;

  FOREACH table_name IN ARRAY tables LOOP
    IF NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = table_name AND contype = 'p')
      OR NOT EXISTS (SELECT FROM pg_class WHERE oid = table_name AND relrowsecurity)
      OR NOT EXISTS (SELECT FROM pg_policy WHERE polrelid = table_name) THEN
      RAISE EXCEPTION 'Missing primary key or row security on %', table_name;
    END IF;
    IF NOT EXISTS (
      SELECT FROM pg_constraint WHERE conrelid = table_name AND contype = 'f' AND convalidated
        AND confrelid = CASE WHEN table_name = 'nutri.recipe_items'::regclass
          THEN 'nutri.recipes'::regclass ELSE 'auth.users'::regclass END
    ) THEN
      RAISE EXCEPTION 'Missing owner or recipe foreign key on %', table_name;
    END IF;

    row_filter := CASE table_name
      WHEN 'nutri.foods'::regclass THEN 'owner = auth.uid() OR owner IS NULL'
      WHEN 'nutri.recipe_items'::regclass THEN
        'EXISTS (SELECT FROM nutri.recipes r WHERE r.id = recipe_id AND r.owner = auth.uid())'
      ELSE 'owner = auth.uid()'
    END;
    FOR viewer IN
      SELECT owner FROM (SELECT DISTINCT owner FROM nutri.entries ORDER BY owner LIMIT 2) AS owners
      UNION ALL SELECT gen_random_uuid()
    LOOP
      PERFORM set_config('request.jwt.claim.sub', viewer::text, true);
      EXECUTE format('SELECT count(*) FROM %s WHERE %s', table_name, row_filter) INTO expected;
      SET LOCAL ROLE authenticated;
      EXECUTE format('SELECT count(*), count(*) FILTER (WHERE %s) FROM %s', row_filter, table_name)
        INTO visible, allowed;
      RESET ROLE;
      IF visible <> expected OR allowed <> expected THEN
        RAISE EXCEPTION 'Read isolation mismatch on %', table_name;
      END IF;
    END LOOP;
  END LOOP;
END
$$;
