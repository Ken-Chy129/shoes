const fs = require('fs');
const path = require('path');

describe('StockX purchase task options', () => {
  it('offers create, update, and delete bid purchase operations', () => {
    const source = fs.readFileSync(path.join(__dirname, 'taskOptions.ts'), 'utf8');

    expect(source).toContain("{label: '创建出价', value: 'create_bids'}");
    expect(source).toContain("{label: '修改出价', value: 'update_bids'}");
    expect(source).toContain("{label: '撤销出价', value: 'delete_bids'}");
  });

  it('registers StockX lightning price down task option and creation form controls', () => {
    const optionsSource = fs.readFileSync(path.join(__dirname, 'taskOptions.ts'), 'utf8');
    const pageSource = fs.readFileSync(path.join(__dirname, 'index.tsx'), 'utf8');
    const modalSource = fs.readFileSync(path.join(__dirname, '../components/TaskItemModal.tsx'), 'utf8');

    expect(optionsSource).toContain("lightning_price_down: '闪电压价'");
    expect(optionsSource).toContain("{label: TASK_TYPE_LABELS.lightning_price_down, value: 'lightning_price_down'}");
    expect(pageSource).toContain('name="lightningDiffThreshold"');
    expect(pageSource).toContain('name="noLightningAction"');
    expect(pageSource).toContain("hasExcel !== false");
    expect(pageSource).toContain("taskId: record.id, accountId: record.accountName");
    expect(modalSource).toContain("isLightningPriceDown ? '采用成本价' : '毒价格'");
  });
});
