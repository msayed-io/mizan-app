BEGIN;

CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA extensions;

CREATE TABLE IF NOT EXISTS public.households (
  id text PRIMARY KEY DEFAULT gen_random_uuid()::text,
  name text NOT NULL CHECK (length(trim(name)) BETWEEN 1 AND 120),
  owner_id uuid NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
  invite_code text NOT NULL UNIQUE,
  monthly_quota_gb numeric(14,4) NOT NULL DEFAULT 0 CHECK (monthly_quota_gb >= 0),
  created_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now()),
  updated_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now())
);

CREATE TABLE IF NOT EXISTS public.household_members (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id text NOT NULL REFERENCES public.households(id) ON DELETE CASCADE,
  user_id uuid REFERENCES auth.users(id) ON DELETE CASCADE,
  role text NOT NULL DEFAULT 'member' CHECK (role IN ('owner', 'member')),
  display_name text,
  avatar_url text,
  is_active boolean NOT NULL DEFAULT true,
  joined_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now()),
  invite_token text UNIQUE,
  created_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now()),
  CONSTRAINT household_members_household_user_key UNIQUE (household_id, user_id)
);

CREATE TABLE IF NOT EXISTS public.devices (
  device_key text PRIMARY KEY CHECK (length(trim(device_key)) BETWEEN 1 AND 200),
  user_id uuid NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
  household_id text NOT NULL REFERENCES public.households(id) ON DELETE CASCADE,
  model text NOT NULL DEFAULT '',
  manufacturer text NOT NULL DEFAULT '',
  os_version text NOT NULL DEFAULT '',
  home_ssid text NOT NULL DEFAULT '',
  quota_limit_gb numeric(14,4) NOT NULL DEFAULT 0 CHECK (quota_limit_gb >= 0),
  current_usage_gb numeric(14,4) NOT NULL DEFAULT 0 CHECK (current_usage_gb >= 0),
  is_blocked boolean NOT NULL DEFAULT false,
  is_vpn_enforced boolean NOT NULL DEFAULT false,
  is_admin_active boolean NOT NULL DEFAULT false,
  is_active boolean NOT NULL DEFAULT true,
  last_seen_at timestamptz,
  latest_ssid text NOT NULL DEFAULT '',
  latest_bssid text NOT NULL DEFAULT '',
  latest_gateway_ip text NOT NULL DEFAULT '',
  latest_wifi_band text NOT NULL DEFAULT '',
  latest_security_type text NOT NULL DEFAULT '',
  latest_signal_percent integer,
  latest_link_speed_mbps integer,
  service_heartbeat_at timestamptz,
  last_policy_sync_at timestamptz,
  last_telemetry_upload_at timestamptz,
  vpn_state text NOT NULL DEFAULT 'UNKNOWN',
  network_state text NOT NULL DEFAULT 'UNKNOWN',
  permission_health text NOT NULL DEFAULT 'UNKNOWN',
  tracking_enabled boolean NOT NULL DEFAULT false,
  tracking_started_at timestamptz,
  baseline_rx_bytes bigint NOT NULL DEFAULT 0 CHECK (baseline_rx_bytes >= 0),
  baseline_tx_bytes bigint NOT NULL DEFAULT 0 CHECK (baseline_tx_bytes >= 0),
  network_updated_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now()),
  updated_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now())
);

CREATE TABLE IF NOT EXISTS public.quota_policies (
  device_key text PRIMARY KEY REFERENCES public.devices(device_key) ON DELETE CASCADE,
  household_id text NOT NULL REFERENCES public.households(id) ON DELETE CASCADE,
  user_id uuid REFERENCES auth.users(id) ON DELETE SET NULL,
  monthly_limit_gb numeric(14,4) NOT NULL DEFAULT 0 CHECK (monthly_limit_gb >= 0),
  warning_threshold_percent integer NOT NULL DEFAULT 85 CHECK (warning_threshold_percent BETWEEN 1 AND 100),
  home_ssid text NOT NULL DEFAULT '',
  target_bssid text NOT NULL DEFAULT '',
  enforce_vpn_block boolean NOT NULL DEFAULT false,
  is_blocked boolean NOT NULL DEFAULT false,
  blocked_scope text NOT NULL DEFAULT 'TARGET_WIFI_ONLY' CHECK (blocked_scope = 'TARGET_WIFI_ONLY'),
  policy_version bigint NOT NULL DEFAULT 1 CHECK (policy_version >= 1),
  policy_updated_at timestamptz,
  reason text,
  reset_day_of_month smallint NOT NULL DEFAULT 1 CHECK (reset_day_of_month BETWEEN 1 AND 31),
  created_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now()),
  updated_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now())
);

CREATE TABLE IF NOT EXISTS public.usage_snapshots (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  device_key text NOT NULL REFERENCES public.devices(device_key) ON DELETE CASCADE,
  upload_bytes bigint NOT NULL DEFAULT 0 CHECK (upload_bytes >= 0),
  download_bytes bigint NOT NULL DEFAULT 0 CHECK (download_bytes >= 0),
  total_bytes bigint NOT NULL DEFAULT 0 CHECK (total_bytes >= 0),
  consumed_gb numeric(14,4) NOT NULL DEFAULT 0 CHECK (consumed_gb >= 0),
  ssid text NOT NULL DEFAULT '',
  gateway_ip text NOT NULL DEFAULT '',
  wifi_band text NOT NULL DEFAULT '',
  security_type text NOT NULL DEFAULT '',
  signal_percent integer,
  link_speed_mbps integer,
  tracking_started_at timestamptz,
  baseline_rx_bytes bigint NOT NULL DEFAULT 0 CHECK (baseline_rx_bytes >= 0),
  baseline_tx_bytes bigint NOT NULL DEFAULT 0 CHECK (baseline_tx_bytes >= 0),
  timestamp timestamptz NOT NULL DEFAULT timezone('utc'::text, now())
);

CREATE TABLE IF NOT EXISTS public.app_usage_records (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  device_key text NOT NULL REFERENCES public.devices(device_key) ON DELETE CASCADE,
  user_id uuid REFERENCES auth.users(id) ON DELETE SET NULL,
  package_name text NOT NULL DEFAULT '',
  app_name text NOT NULL DEFAULT '',
  usage_bytes bigint NOT NULL DEFAULT 0 CHECK (usage_bytes >= 0),
  usage_gb numeric(14,4) NOT NULL DEFAULT 0 CHECK (usage_gb >= 0),
  recorded_date date NOT NULL DEFAULT current_date,
  created_at timestamptz NOT NULL DEFAULT timezone('utc'::text, now())
);

CREATE INDEX IF NOT EXISTS idx_household_members_user_active
  ON public.household_members (user_id, is_active);
CREATE INDEX IF NOT EXISTS idx_household_members_household
  ON public.household_members (household_id);
CREATE INDEX IF NOT EXISTS idx_devices_household_last_seen
  ON public.devices (household_id, last_seen_at DESC);
CREATE INDEX IF NOT EXISTS idx_devices_user_id
  ON public.devices (user_id);
CREATE INDEX IF NOT EXISTS idx_quota_policies_household
  ON public.quota_policies (household_id);
CREATE INDEX IF NOT EXISTS idx_usage_snapshots_device_timestamp
  ON public.usage_snapshots (device_key, timestamp DESC);
CREATE INDEX IF NOT EXISTS idx_app_usage_records_device_date
  ON public.app_usage_records (device_key, recorded_date DESC);
CREATE INDEX IF NOT EXISTS idx_app_usage_records_user_date
  ON public.app_usage_records (user_id, recorded_date DESC);

CREATE OR REPLACE FUNCTION public.is_household_owner(p_household_id text)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
  SELECT EXISTS (
    SELECT 1 FROM public.households h
    WHERE h.id = p_household_id AND h.owner_id = auth.uid()
  );
$$;

CREATE OR REPLACE FUNCTION public.is_household_member(p_household_id text)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
  SELECT EXISTS (
    SELECT 1 FROM public.household_members hm
    WHERE hm.household_id = p_household_id
      AND hm.user_id = auth.uid()
      AND COALESCE(hm.is_active, true)
  );
$$;

REVOKE ALL ON FUNCTION public.is_household_owner(text) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.is_household_member(text) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.is_household_owner(text) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.is_household_member(text) TO authenticated, service_role;

ALTER TABLE public.households ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.household_members ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.devices ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.quota_policies ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.usage_snapshots ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.app_usage_records ENABLE ROW LEVEL SECURITY;

GRANT SELECT, UPDATE ON public.households TO authenticated;
GRANT SELECT ON public.household_members TO authenticated;
GRANT SELECT, INSERT, UPDATE ON public.devices TO authenticated;
GRANT SELECT, INSERT, UPDATE ON public.quota_policies TO authenticated;
GRANT SELECT, INSERT ON public.usage_snapshots TO authenticated;
GRANT SELECT, INSERT ON public.app_usage_records TO authenticated;

DROP POLICY IF EXISTS households_select_owner_or_member ON public.households;
CREATE POLICY households_select_owner_or_member
ON public.households FOR SELECT TO authenticated
USING (owner_id = auth.uid() OR public.is_household_member(id));

DROP POLICY IF EXISTS devices_insert_member_device ON public.devices;
CREATE POLICY devices_insert_member_device
ON public.devices FOR INSERT TO authenticated
WITH CHECK (
  user_id = auth.uid()
  AND (public.is_household_member(household_id) OR public.is_household_owner(household_id))
);

DROP POLICY IF EXISTS usage_snapshots_insert_own_device ON public.usage_snapshots;
CREATE POLICY usage_snapshots_insert_own_device
ON public.usage_snapshots FOR INSERT TO authenticated
WITH CHECK (
  EXISTS (
    SELECT 1 FROM public.devices d
    WHERE d.device_key = usage_snapshots.device_key AND d.user_id = auth.uid()
  )
);

DROP POLICY IF EXISTS app_usage_records_insert_own_device ON public.app_usage_records;
CREATE POLICY app_usage_records_insert_own_device
ON public.app_usage_records FOR INSERT TO authenticated
WITH CHECK (
  user_id = auth.uid()
  AND EXISTS (
    SELECT 1 FROM public.devices d
    WHERE d.device_key = app_usage_records.device_key AND d.user_id = auth.uid()
  )
);

COMMIT;
