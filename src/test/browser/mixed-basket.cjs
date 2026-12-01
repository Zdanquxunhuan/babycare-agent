const assert = require('node:assert/strict');
const {chromium} = require('playwright');

(async () => {
  const browser = await chromium.launch({executablePath:process.env.CHROME_PATH, headless:true});
  try {
    const page = await browser.newPage();
    await page.goto(process.env.BABYCARE_URL || 'http://127.0.0.1:18136');
    await page.locator('#login select').selectOption('direct');
    await page.locator('#login input').fill(process.env.BABYCARE_DEMO_PASSWORD || 'BabyCare-demo');
    await page.locator('#login button').click();
    await page.locator('#fresh').click();
    await page.waitForFunction(() => !document.querySelector('#fresh').disabled);

    async function ask(text) {
      await page.locator('#question').fill(text);
      const response = page.waitForResponse(r => r.url().endsWith('/messages'));
      await page.getByRole('button',{name:'发送',exact:true}).click();
      const result = await response;
      assert.equal(result.status(),200);
      await page.waitForFunction(() => document.querySelector('#question').value==='');
      return (await result.json()).turns.at(-1).reply;
    }
    await ask('我要两包 L 码纸尿裤，总共 220 元，最好绒朵。');
    const last = page.locator('#history article').last();
    assert.match(await last.innerText(), /只剩 1 包/);
    await ask('留一包绒朵，另一包可以换牌子。');
    assert.match(await last.innerText(), /超出总预算 5 元/);
    async function checkItems() {
      const rows = await last.locator('table tr').allInnerTexts();
      assert.equal(rows.length, 3);
      assert.match(rows[1], /绒朵.*纸尿裤.*119/);
      assert.match(rows[2], /芽禾.*纸尿裤.*106/);
      assert.match(await last.innerText(), /225 元/);
    }
    await checkItems();
    const resumed = page.waitForResponse(r => r.url().endsWith('/conversations/current'));
    await page.reload();
    assert.equal((await resumed).status(),200);
    await ask('那最多再加 10 块。');
    await checkItems();
    assert.match(await last.innerText(), /预算还余 5 元/);
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode=1; });
