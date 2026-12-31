-- V2 used local database time for VIDEO_READY; V3 schedules in UTC.
-- Make any still-pending legacy event immediately eligible for dispatch.
UPDATE media_events
SET available_at = UTC_TIMESTAMP(3)
WHERE event_type = 'VIDEO_READY'
  AND status = 'PENDING'
  AND available_at IS NULL;
