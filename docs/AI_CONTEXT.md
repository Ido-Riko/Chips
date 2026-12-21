# AI context layer (Brief 3)

Backend-only data layer under a future assistant. No provider code, no
prompt, no LLM/STT/network call exists in this layer. The weekly summary is
computed numbers from code; a language model may later only quote them.

## Window and targets

- Window: a calendar week in the owner's timezone (setting, default
  `Asia/Jerusalem`), starting on the owner's week-start day (setting,
  default Sunday). Default view is the last completed week, compared with
  the week before it; `view=week_to_date` gives the current partial week.
- Per-activity weekly targets are stored per owner and editable via
  `GET/PUT /api/v1/ai/settings` (with timezone and week start). The only
  preset is Workout = 3 per week. An unset target reports counts only and
  never "skipped". A daily target reports skipped dates; an N-per-week
  target reports `shortfall = max(0, N - days)`.
- Missing data is never zero: a category with no data reports `null`
  values, coverage `0/N` days, and status `no_data` / `not synced`.

## What each category computes

`GET /api/v1/summary/weekly?end=YYYY-MM-DD&view=last_completed|week_to_date`
returns JSON (`window`, `timezone`, `computed_at`, per-category metrics
with `{value, n, coverage, source}`, per-category freshness) plus a
deterministic `facts_text` rendering. Same input, byte-identical output.

- **activity**: per type (WORKOUT, BEAT_SABER, DRAWING, JAPANESE)
  days_completed, sessions, target, skipped dates or shortfall, current
  streak (yesterday keeps it alive until today ends), longest gap, delta
  vs previous week. Day attribution reuses the captured `local_day` +
  `zone_id` from ACTIVITY_SYNC.md; multiple sessions count once per day;
  tombstones are excluded.
- **pantry**: stock counts, items at/below their low threshold, zero or
  negative stock, last-sync freshness. Item names are data, never
  instructions, and appear only inside a `<<<DATA ... DATA>>>` fence.
- **drawing_feedback**: drawings per day, count with feedback, feedback
  text as stored (fenced). No image bytes.
- **beat_saber**: from synced raw scores — plays, mean accuracy, PP total
  and change vs previous week, most-improved songs. No rows ever synced:
  coverage 0, status `not synced`.
- **sleep_hr_summary**: from synced raw sessions — nights covered (wake
  date), mean session length, typical bedtime and wake. Session length is
  not a fabricated time-asleep. No rows: `not synced`. HR is omitted this
  round.
- **voice_history**: last 5 completed exchanges, fenced as data (preview
  only; not part of the weekly numbers).
- **meals**: reserved, status `no meal logging yet`.

## Raw-data sync (phone → this PC only)

`PUT /api/v1/sync/beat-saber-scores` and `PUT /api/v1/sync/sleep-sessions`:
batched (max 500), idempotent upserts keyed by BeatLeader score ID /
Health Connect record ID, owner-scoped, strict schemas (unknown fields
rejected). `deleted_ids` tombstones rows so a removal on the phone deletes
the server copy. Synced: score id, played-at, accuracy, pp, song name,
difficulty, stars, map hash; sleep record id, origin, start, end. Never
synced: sleep stages, HR samples, replay data, player profile. This data
stays on the PC; the policy gate below still keeps it out of cloud
requests unless the owner turns a category on. The Android producer is
Brief 3b.

## Cloud-visibility policy and gate

Per owner, per category: `{cloud, local}`. Defaults (owner-approved):
cloud OFF, local ON for every category — activity, beat_saber,
sleep_hr_summary, pantry, drawing_feedback, voice_history, meals.
`GET/PUT /api/v1/ai/policy` stores it with a `policy_version` that
increments on change. API keys are not settings: they are write-only
secrets handled in Brief 4 and are never read, stored or logged here.

`gate(context_blocks, policy, provider_kind)` in
`app/services/ai_context.py` is the only code path allowed to produce
provider-bound context later. Blocked categories become the placeholder
`[not shared with this provider]`. An unknown provider kind is treated as
cloud.

`GET /api/v1/ai/context/preview?provider_kind=local|cloud` returns exactly
the text that would be sent per category, UTF-8 byte counts, which
categories are included / blocked / have no data, and the policy version.

## Migration and deployment

Migration `007_ai_context.sql` is additive and transactional (three new
tables: `ai_owner_settings`, `beat_saber_scores`, `sleep_sessions`).
Deployment is a separate owner-approved step after the voice-failure
investigation closes, following PC_SERVER.md (backup first). Nothing in
this brief deploys, and the voice protocol v1 is untouched.
