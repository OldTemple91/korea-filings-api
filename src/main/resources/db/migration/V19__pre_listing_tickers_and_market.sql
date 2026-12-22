-- Round-27: repair two company-derived fields.

-- 1) Filings made before a company listed were stored without a ticker
--    and never updated after listing. CompanyRepository now repeats this
--    after every directory sync.
UPDATE disclosure d
   SET ticker = c.ticker,
       corp_name_eng = COALESCE(d.corp_name_eng, c.name_en)
  FROM company c
 WHERE d.corp_code = c.corp_code
   AND d.ticker IS NULL;

UPDATE disclosure_summary s
   SET ticker_tags = to_jsonb(ARRAY[d.ticker])
  FROM disclosure d
 WHERE d.rcpt_no = s.rcpt_no
   AND d.ticker IS NOT NULL
   AND s.ticker_tags = '[]'::jsonb;

-- 2) market was guessed from the ticker number and wrong for many
--    companies. Reconciliation now fills it from DART's corp_cls;
--    until then unknown is better than wrong.
UPDATE company SET market = NULL;
