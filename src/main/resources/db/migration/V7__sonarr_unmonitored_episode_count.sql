-- How many of the series' episodes Sonarr is not monitoring, specials (season 0) excluded, counted from the per-series
-- episode list the refresh already fetches. Drives the "all episodes monitored" validator. Null means unknown (not in
-- Sonarr, or not refreshed since this column was added), not zero.
ALTER TABLE public.tv_request
    ADD COLUMN sonarr_unmonitored_episode_count integer;
