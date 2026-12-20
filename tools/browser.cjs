// Optional end-to-end check. Uses the actual JAR, never a fixture API.
const {chromium} = require('playwright');
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const {mkdirSync} = require('node:fs');
const {resolve,join} = require('node:path');
const assert = require('node:assert/strict');

const root = resolve(__dirname,'..');
const java = process.argv[2] || (process.env.JAVA_HOME ? join(process.env.JAVA_HOME,'bin','java') : 'java');

async function withServer(args, fn) {
  const srv = spawn(java,['-Xmx2g','-jar','dist/TraceLoom.jar','--port','0',...args],
      {cwd:root,windowsHide:true,stdio:['ignore','pipe','inherit']});
  const done = once(srv,'exit');
  let timer;
  try {
    const url = await new Promise((ok,bad)=>{
      let message = '';
      timer = setTimeout(()=>bad(Error('JAR startup timeout')),60000);
      srv.once('error',bad);
      srv.once('exit',code=>bad(Error('JAR exit code '+code)));
      srv.stdout.on('data',text=>{
        message += text;
        const match = message.match(/http:\/\/127\.0\.0\.1:\d+\//);
        if (match) ok(match[0]);
      });
    });
    await fn(url);
  } finally {
    clearTimeout(timer);
    if (srv.pid && srv.exitCode === null) srv.kill();
    if (srv.pid) await done;
  }
}

(async()=>{
  mkdirSync(resolve(root,'.work/screens'),{recursive:true});
  const file = name => resolve(root,'.work/screens',name+'.png');
  const browser = await chromium.launch({channel:process.env.TRACELOOM_BROWSER || 'chrome',headless:true});
  const errors=[];
  try {
    const page = await browser.newPage({viewport:{width:1440,height:920}});
    page.on('pageerror',e=>errors.push(e.message));
    page.on('request',r=>{if (!r.url().startsWith('http://127.0.0.1:')) errors.push('unexpected network request');});
    const wait = async()=>page.waitForSelector('#data[aria-busy="false"]:visible');
    async function action(fn) {
      const response = page.waitForResponse(r=>r.url().includes('/api/search?'));
      await fn();
      const data=await (await response).json();
      await wait();
      assert.equal(await page.locator('#count').textContent(),data.total.toLocaleString('en-US')+' 条');
      return data;
    }
    const click = selector => action(()=>page.locator(selector).first().click());
    await withServer(['--count','500000','--seed','20260608'],async url=>{
      await page.goto(url);
      await wait();
      assert.equal(await page.locator('#rows .record').count(),50);
      assert.equal(await page.locator('#bars button').count(),48);
      assert.equal(await page.locator('#count').textContent(),'500,000 条');
      await page.screenshot({path:file('console')});
      await click('label.switch');
      const timeout = await click('[data-query]');
      assert.equal(timeout.scan.equal,true);
      assert.equal(timeout.total,4261);
      assert.equal(await page.locator('#equal').textContent(),'结果一致');
      await click('#more');
      assert.equal(await page.locator('#rows .record').count(),100);
      await page.locator('.record').first().click();
      const trace = await click('#trace');
      assert.ok(trace.hits.length>1 && trace.hits.every(e=>e.traceId===timeout.hits[0].traceId));
      assert.equal(trace.scan.equal,true);
      await page.waitForSelector('#timeline .event');
      assert.equal(await page.locator('#timeline .event').count(),trace.hits.length);
      await page.evaluate(()=>window.scrollTo(0,0));
      await page.mouse.move(5,5);
      await page.screenshot({path:file('trace')});
      await page.locator('#lanes .event').first().click();
      await page.waitForSelector('#details[open]');
      await page.keyboard.press('Escape');
      await page.setViewportSize({width:390,height:844});
      assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'trace overflow');
      await page.setViewportSize({width:1440,height:920});
      await click('#back');
      const window = await click('#bars .bar:not([disabled])');
      assert.ok(window.total>0 && window.total<timeout.total);
      assert.equal(await page.locator('#period').inputValue(),'custom');
      await click('#clear');
      for(const width of [320,390,768,1100,1366]){
        await page.setViewportSize({width,height:840});
        await page.evaluate(()=>window.scrollTo(0,0));
        assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1), 'overflow '+width);
        if(width===390) await page.screenshot({path:file('mobile')});
      }
      await page.setViewportSize({width:1280,height:800});
      await page.fill('#q','termnotfound123');
      const empty = await click('#submit');
      assert.equal(empty.total,0);
      await page.waitForSelector('#rows .empty');
    });
    await withServer(['--file','examples/demo.tsv'],async url=>{
      await page.goto(url);
      await wait();
      const leader = await click('#topServices button');
      assert.equal(await page.locator('#service').inputValue(), 'gateway');
      assert.equal(leader.total, 6);
      assert.ok(leader.hits.every(row=>row.service==='gateway'));
      assert.equal(await page.locator('#topServices').isVisible(),false);
      await action(()=>page.selectOption('#service','payments'));
      await action(()=>page.selectOption('#level','ERROR'));
      await page.fill('#q','支付 超时');
      const body = await click('#submit');
      assert.equal(body.total,2);
      await page.locator('.record').first().click();
      const t=await click('#trace');
      assert.ok(t.hits.every(e=>e.traceId===body.hits[0].traceId));
      await page.fill('#q','trace:a420cafe01 支付 超时 retry');
      const scoped = await click('#submit');
      assert.deepEqual(scoped.hits.map(e=>e.id),[19]);
      assert.equal(await page.locator('#timeline .event:visible').count(),1);
      assert.equal(await page.locator('#trailLabel').textContent(),'追踪 a420cafe01');
    });
    assert.deepEqual(errors,[]);
    console.log('Browser OK: JAR + 500k events, drill-down, chart, mobile, UTF-8 TSV.');
  } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1;});
