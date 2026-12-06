CREATE OR REPLACE FUNCTION public.create_household(
  p_name text,
  p_monthly_quota_gb numeric DEFAULT 0,
  p_target_ssid text DEFAULT ''
)
RETURNS text
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, auth, pg_temp
AS $$
DECLARE
  v_user_id uuid := auth.uid();
  v_household_id text := gen_random_uuid()::text;
  v_invite_code text := 'MZN-' || upper(substr(encode(extensions.gen_random_bytes(12), 'hex'), 1, 20));
BEGIN
  IF v_user_id IS NULL OR NULLIF(trim(p_name), '') IS NULL THEN
    RAISE EXCEPTION 'invalid_household_request';
  END IF;

  INSERT INTO public.households (id, name, owner_id, invite_code, monthly_quota_gb)
  VALUES (v_household_id, trim(p_name), v_user_id, v_invite_code, greatest(coalesce(p_monthly_quota_gb, 0), 0));

  INSERT INTO public.household_members (household_id, user_id, role, display_name, is_active, joined_at)
  SELECT v_household_id, v_user_id, 'owner',
         coalesce(u.raw_user_meta_data ->> 'full_name', u.raw_user_meta_data ->> 'name'),
         true, timezone('utc'::text, now())
  FROM auth.users u WHERE u.id = v_user_id;

  INSERT INTO public.gateway_system_settings (household_id, target_ssid)
  VALUES (v_household_id, coalesce(trim(p_target_ssid), ''));

  RETURN v_household_id;
END;
$$;
