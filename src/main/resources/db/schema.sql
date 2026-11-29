-- apt-price-tracker SQLite 스키마 (storage.type=sqlite)
-- 앱 시작 시 매번 실행된다. 모든 구문은 IF NOT EXISTS 라서 다시 실행해도 안전하다.
-- 가격은 만원 단위 정수, 시각은 KST ISO 문자열(2026-11-28T13:44:16).

-- 법정동
CREATE TABLE IF NOT EXISTS regions (
  cortar_no   TEXT PRIMARY KEY,                 -- '1159010200'
  sido        TEXT NOT NULL,                    -- '서울시'
  sigungu     TEXT NOT NULL,                    -- '동작구'
  dong        TEXT NOT NULL,                    -- '상도동'
  name        TEXT GENERATED ALWAYS AS (sido || sigungu || dong) STORED  -- '서울시동작구상도동'
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_regions_name ON regions(name);

-- 단지 (네이버 단지번호 기준)
CREATE TABLE IF NOT EXISTS complexes (
  complex_no     TEXT PRIMARY KEY,              -- hscpNo
  cortar_no      TEXT NOT NULL REFERENCES regions(cortar_no),
  name           TEXT NOT NULL,
  households     INTEGER,
  approved_year  TEXT,
  updated_at     TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_complexes_cortar ON complexes(cortar_no);

-- 수집 필터 설정: 'dongjak-500', 'geoje-500' …
CREATE TABLE IF NOT EXISTS filter_settings (
  id              TEXT PRIMARY KEY,
  description     TEXT,
  min_households  INTEGER,
  min_pyeong      INTEGER NOT NULL DEFAULT 20,
  max_pyeong      INTEGER NOT NULL DEFAULT 39,
  enabled         INTEGER NOT NULL DEFAULT 1
);

-- 단지 단위 선택
CREATE TABLE IF NOT EXISTS filter_setting_complexes (
  filter_setting_id  TEXT NOT NULL REFERENCES filter_settings(id),
  complex_no         TEXT NOT NULL REFERENCES complexes(complex_no),
  PRIMARY KEY (filter_setting_id, complex_no)
);

-- 동 단위 선택. all_complexes=1이면 그 동의 complexes 전체가 수집 대상.
CREATE TABLE IF NOT EXISTS filter_setting_regions (
  filter_setting_id  TEXT NOT NULL REFERENCES filter_settings(id),
  cortar_no          TEXT NOT NULL REFERENCES regions(cortar_no),
  all_complexes      INTEGER NOT NULL DEFAULT 1 CHECK (all_complexes IN (0, 1)),
  PRIMARY KEY (filter_setting_id, cortar_no)
);

-- 필터 하나의 수집 대상 단지 = 직접 고른 단지 ∪ 전체 선택한 동의 모든 단지
CREATE VIEW IF NOT EXISTS v_filter_targets AS
SELECT f.filter_setting_id, c.cortar_no, c.complex_no
FROM filter_setting_complexes f JOIN complexes c USING (complex_no)
UNION
SELECT r.filter_setting_id, c.cortar_no, c.complex_no
FROM filter_setting_regions r JOIN complexes c USING (cortar_no)
WHERE r.all_complexes = 1;

-- 수집 실행 기록
CREATE TABLE IF NOT EXISTS collection_runs (
  id                 INTEGER PRIMARY KEY AUTOINCREMENT,
  runner             TEXT NOT NULL,             -- 'TARGETS' | 'DAEBANG' | 'BOT'
  filter_setting_id  TEXT REFERENCES filter_settings(id),
  started_at         TEXT NOT NULL,
  finished_at        TEXT,
  result             TEXT NOT NULL,             -- 'RUNNING' | 'OK' | 'PARTIAL' | 'ABUSE_STOPPED' | 'FAILED'
  new_visible        INTEGER,
  candidate_changed  INTEGER,
  off_market_changed INTEGER,
  relisted_changed   INTEGER
);

CREATE TABLE IF NOT EXISTS run_regions (
  run_id         INTEGER NOT NULL REFERENCES collection_runs(id),
  cortar_no      TEXT NOT NULL REFERENCES regions(cortar_no),
  result         TEXT NOT NULL,                 -- 'OK' | 'BLOCKED' | 'FAILED'
  listing_count  INTEGER,
  message        TEXT,
  PRIMARY KEY (run_id, cortar_no)
);

-- 매물: 매물별 최신 상태 1행
CREATE TABLE IF NOT EXISTS listings (
  entity_id           TEXT PRIMARY KEY,
  article_no          TEXT NOT NULL,
  complex_no          TEXT NOT NULL REFERENCES complexes(complex_no),
  same_addr_hash      TEXT,
  building_name       TEXT,
  title               TEXT NOT NULL,
  feature_desc        TEXT,
  tags                TEXT,                     -- JSON 배열 문자열
  price               INTEGER NOT NULL,
  floor               TEXT,
  area_supply_sqm     REAL,
  area_exclusive_sqm  REAL,
  pyeong              INTEGER NOT NULL,
  url                 TEXT,
  status              TEXT NOT NULL CHECK (status IN
                        ('ACTIVE','OFF_MARKET_CANDIDATE','OFF_MARKET','RELISTED')),
  miss_count          INTEGER NOT NULL DEFAULT 0,
  first_seen_at       TEXT NOT NULL,
  last_seen_at        TEXT NOT NULL,
  status_changed_at   TEXT NOT NULL,
  off_market_at       TEXT,
  updated_at          TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_listings_complex_pyeong ON listings(complex_no, pyeong, status);
CREATE INDEX IF NOT EXISTS idx_listings_status ON listings(status, last_seen_at);

-- 호가 변동: 처음 봤을 때와 가격이 바뀔 때만 1행
CREATE TABLE IF NOT EXISTS listing_price_history (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  entity_id    TEXT NOT NULL REFERENCES listings(entity_id),
  price        INTEGER NOT NULL,
  observed_at  TEXT NOT NULL,
  run_id       INTEGER REFERENCES collection_runs(id)
);
CREATE INDEX IF NOT EXISTS idx_price_hist_entity ON listing_price_history(entity_id, observed_at);

-- 상태 전환 기록
CREATE TABLE IF NOT EXISTS listing_status_history (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  entity_id    TEXT NOT NULL REFERENCES listings(entity_id),
  from_status  TEXT,
  to_status    TEXT NOT NULL,
  changed_at   TEXT NOT NULL,
  run_id       INTEGER REFERENCES collection_runs(id)
);

-- 실거래 (국토부 + 직접 입력). 테이블만 만들어 두고, 적재는 다음 단계.
CREATE TABLE IF NOT EXISTS trades (
  id                  INTEGER PRIMARY KEY AUTOINCREMENT,
  source              TEXT NOT NULL CHECK (source IN ('MOLIT','MANUAL')),
  complex_no          TEXT REFERENCES complexes(complex_no),
  apt_name            TEXT NOT NULL,
  umd                 TEXT,
  building_dong       TEXT,
  jibun               TEXT,
  area_exclusive_sqm  REAL,
  floor               INTEGER,
  price               INTEGER NOT NULL,
  contract_date       TEXT NOT NULL,
  cancelled           INTEGER NOT NULL DEFAULT 0,
  cancel_date         TEXT,
  UNIQUE (source, apt_name, building_dong, floor, area_exclusive_sqm, price, contract_date)
);
CREATE INDEX IF NOT EXISTS idx_trades_complex ON trades(complex_no, contract_date);

-- 평형별 시세 (같은 평형 = 전용면적 반올림)
CREATE VIEW IF NOT EXISTS v_complex_pyeong_stats AS
SELECT complex_no,
       ROUND(area_exclusive_sqm) AS exclusive_sqm,
       MIN(pyeong)  AS pyeong,
       COUNT(*)     AS listing_count,
       MIN(price)   AS min_price,
       AVG(price)   AS avg_price,
       MAX(price)   AS max_price
FROM listings
WHERE status IN ('ACTIVE','RELISTED')
GROUP BY complex_no, ROUND(area_exclusive_sqm);
