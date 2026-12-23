-- Phase 9: carry the distributed-trace context THROUGH the outbox.
--
-- The outbox relay runs later, on a scheduler thread: without help, the Kafka event would start a brand-new trace
-- and the "Publish" click → Kafka → consumers chain would be broken in two. We store the W3C trace context of the
-- business transaction (e.g. "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01") next to the event; the
-- relay resumes that trace before sending, so the Kafka header continues the ORIGINAL trace.
-- NULL = written without an active trace (older rows, tests): the relay just sends it in its own trace.
ALTER TABLE outbox ADD COLUMN trace_parent text;
