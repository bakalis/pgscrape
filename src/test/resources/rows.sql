-- Rows that are easy to copy wrongly.
CREATE SCHEMA cfg;
CREATE TYPE cfg.level AS ENUM ('low', 'high');
CREATE TYPE cfg.pair AS (a int, b text);
CREATE FUNCTION cfg.level_text(cfg.level) RETURNS text LANGUAGE sql IMMUTABLE AS $$ SELECT 'level!' $$;
CREATE CAST (cfg.level AS text) WITH FUNCTION cfg.level_text(cfg.level);
CREATE TABLE cfg.kinds (
  id int GENERATED ALWAYS AS IDENTITY PRIMARY KEY, t text, c char(5), v varchar(9), n numeric,
  f8 float8, f4 float4, b bool, by bytea, d date, ts timestamp, tz timestamptz, i interval, j json,
  jb jsonb, x xml, u uuid, ip inet, m money, ia int[], ta text[], r int4range, p point, bits varbit,
  l cfg.level, la cfg.level[], pr cfg.pair, v2 tsvector, doubled int GENERATED ALWAYS AS (id * 2) STORED);
INSERT INTO cfg.kinds (t, c, v, n, f8, f4, b, by, d, ts, tz, i, j, jb, x, u, ip, m, ia, ta, r, p, bits, l, la, pr, v2)
VALUES (E'quote '' back \\ tab \t line \n cr \r end', 'ab', '', 1.50, 0.1, 0.1, true, '\x00ff5c27', '2024-02-29',
    '2024-01-02 03:04:05.678901', '2024-01-02 03:04:05+05:30', '1 year -2 days 03:00', '{"a" : 1}', '{"b": "\\n"}',
    '<a>é</a>', 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11', '10.0.0.1/8', 12.34, '{1,NULL,3}', '{"a,b","",NULL,"q\"\\"}',
    '[1,5)', '(1,2)', B'101', 'high', '{low,high}', '(1,"x, y")', 'a:1 b:2'),
  ('ünï — 漢字 😀', NULL, 'NULL', 'NaN', 'Infinity', '-Infinity', false, '', 'infinity', '-infinity', 'infinity',
    '-00:00:01', 'null', 'null', NULL, NULL, '::1', -1, '{}', '{{a,b},{c,d}}', 'empty', NULL, B'', 'low', '{}', '(,)', ''),
  (NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL,
    NULL, NULL, NULL, NULL, NULL, NULL, NULL),
  ('\N', '\.', E'\\', -0.0, '-0', 1e-30, NULL, NULL, '0044-03-15 BC', NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL,
    '[0:1]={7,8}', '{NULL,"NULL"}', '(,)', NULL, NULL, NULL, NULL, NULL, NULL);
CREATE TABLE cfg.tree (id serial PRIMARY KEY, parent int REFERENCES cfg.tree, name text UNIQUE);
INSERT INTO cfg.tree (parent, name) SELECT NULL, 'root';
INSERT INTO cfg.tree (parent, name) SELECT 1200 - g + 1, 'n' || g FROM generate_series(1200, 1200) g;
INSERT INTO cfg.tree (parent, name) SELECT 1, 'm' || g FROM generate_series(1, 1200) g;
UPDATE cfg.tree SET parent = 1202 WHERE id = 2;
CREATE TABLE cfg.nokey (a int, b text);
INSERT INTO cfg.nokey VALUES (2, 'x'), (1, NULL), (1, 'a'), (1, 'a');
CREATE TABLE cfg.one (id int PRIMARY KEY, two int);
CREATE TABLE cfg.two (id int PRIMARY KEY, one int REFERENCES cfg.one);
INSERT INTO cfg.one VALUES (1, 1); INSERT INTO cfg.two VALUES (1, 1);
ALTER TABLE cfg.one ADD CONSTRAINT one_two FOREIGN KEY (two) REFERENCES cfg.two;
CREATE TABLE cfg.part (id int, region text, PRIMARY KEY (id, region)) PARTITION BY LIST (region);
CREATE TABLE cfg.part_eu PARTITION OF cfg.part FOR VALUES IN ('eu');
CREATE TABLE cfg.part_us PARTITION OF cfg.part FOR VALUES IN ('us') PARTITION BY RANGE (id);
CREATE TABLE cfg.part_us1 PARTITION OF cfg.part_us FOR VALUES FROM (0) TO (100);
INSERT INTO cfg.part SELECT g, CASE WHEN g % 2 = 0 THEN 'eu' ELSE 'us' END FROM generate_series(1, 20) g;
CREATE TABLE cfg.base (id int PRIMARY KEY); CREATE TABLE cfg.derived (extra text) INHERITS (cfg.base);
INSERT INTO cfg.base VALUES (1); INSERT INTO cfg.derived VALUES (2, 'x');
CREATE TABLE cfg.nothing (); INSERT INTO cfg.nothing DEFAULT VALUES; INSERT INTO cfg.nothing DEFAULT VALUES;
CREATE TABLE cfg."Mixed Case" ("a ""b" int PRIMARY KEY); INSERT INTO cfg."Mixed Case" VALUES (1);
CREATE TABLE cfg."mixed case" (a int PRIMARY KEY); INSERT INTO cfg."mixed case" VALUES (2);
CREATE TABLE cfg.empty (id int PRIMARY KEY);
CREATE TABLE cfg.files (id int PRIMARY KEY, body oid);
INSERT INTO cfg.files VALUES (1, lo_from_bytea(0, '\xdeadbeef')), (2, NULL);
CREATE TABLE cfg.tenants (id int PRIMARY KEY, active bool);
CREATE TABLE cfg.rules (id int PRIMARY KEY, tenant int REFERENCES cfg.tenants);
INSERT INTO cfg.tenants VALUES (1, true), (2, false); INSERT INTO cfg.rules VALUES (1, 1), (2, 2), (3, NULL);
CREATE FUNCTION cfg.noisy() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'fired'; END $$;
CREATE TRIGGER noisy BEFORE INSERT ON cfg.tenants FOR EACH ROW EXECUTE FUNCTION cfg.noisy();
CREATE MATERIALIZED VIEW cfg.summary AS SELECT count(*) AS n FROM cfg.tree;
CREATE TABLE cfg.orders (id bigserial PRIMARY KEY, total int NOT NULL DEFAULT 0);
CREATE TABLE cfg.lines (id bigserial PRIMARY KEY, order_id bigint NOT NULL REFERENCES cfg.orders, amount int NOT NULL);
