WITH o AS (
  INSERT INTO orders (client_request_id, payload)
  VALUES ('test-' || gen_random_uuid()::text,
          '{"city":"Paris","dateFrom":"2026-12-01","dateTo":"2026-12-07","insurance":true,"transfer":true,"flightOption":0,"hotelOption":0}')
  RETURNING id
)
INSERT INTO order_steps (order_id, type, seq, idempotency_key)
SELECT o.id, t.type, t.seq, o.id::text || '-' || t.type || '-0'
FROM o, (VALUES ('FLIGHT',1),('HOTEL',2),('INSURANCE',3),('TRANSFER',4)) AS t(type, seq);
