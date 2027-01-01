-- A01 科目种子（项目自定义科目编码，见 docs/00-core.md 第 3 节与 docs/01-ledger.md 第 1 节）
-- 资产类：1001 库存现金、1002 清算资金（借增贷减）
-- 负债类：2001 个人活期存款、2002 企业活期存款、2101 待清算应付（贷增借减）

INSERT INTO subject (subject_code, subject_name, category, normal_side, status, created_at)
VALUES
    ('1001', '库存现金',     'ASSET',     'DEBIT',  'ACTIVE', UTC_TIMESTAMP(3)),
    ('1002', '清算资金',     'ASSET',     'DEBIT',  'ACTIVE', UTC_TIMESTAMP(3)),
    ('2001', '个人活期存款', 'LIABILITY', 'CREDIT', 'ACTIVE', UTC_TIMESTAMP(3)),
    ('2002', '企业活期存款', 'LIABILITY', 'CREDIT', 'ACTIVE', UTC_TIMESTAMP(3)),
    ('2101', '待清算应付',   'LIABILITY', 'CREDIT', 'ACTIVE', UTC_TIMESTAMP(3));
