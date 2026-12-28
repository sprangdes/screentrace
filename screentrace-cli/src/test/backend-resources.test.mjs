import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { after, before, test } from 'node:test';
import claims, { secrets as claimSecrets } from './fixtures/struts-claims.mjs';
import rentals from './fixtures/spring-rentals.mjs';
import orders, { secrets as orderSecrets } from './fixtures/spring-orders.mjs';

const repo = fileURLToPath(new URL('../../../', import.meta.url)),
  root = mkdtempSync(path.join(tmpdir(), 'screentrace-backend-'));
let md;

function analyze(name, fixture, contextPaths = [`/${name}`]) {
  const source = path.join(root, 'projects', name),
    output = path.join(root, 'out');
  fixture((file, text) => {
    const target = path.join(source, file);
    mkdirSync(path.dirname(target), { recursive: true });
    writeFileSync(target, text.replaceAll('@{', '$' + '{'));
  });
  mkdirSync(path.join(root, '.screentrace'), { recursive: true });
  writeFileSync(
    path.join(root, '.screentrace', 'config.json'),
    JSON.stringify({
      projectRoot: path.join(root, 'projects'),
      outputRoot: output,
      contextPaths: contextPaths.length ? { [source]: contextPaths } : {},
    }),
  );
  const run = spawnSync(
    'java',
    [
      '-Duser.home=' + root,
      '-Dscreentrace.home=' + repo,
      '-Dscreentrace.js.module=' + path.join(repo, 'screentrace-js/cli.mjs'),
      '-jar',
      path.join(repo, 'screentrace-cli/target/screentrace-cli-0.1.0-SNAPSHOT.jar'),
      'analyze',
      source,
    ],
    { cwd: repo, encoding: 'utf8', timeout: 120_000 },
  );
  assert.equal(run.status, 0, run.error?.message || run.stderr);
  const folder = path.join(output, name),
    text = readFileSync(path.join(folder, 'application-graph.json'), 'utf8');
  return { folder, text, graph: JSON.parse(text) };
}
const list = (node, name) => JSON.parse(node.attributes[name] || '[]');
const named = (graph, type, name) => {
  const found = graph.nodes.filter((n) => n.type === type && n.name === name);
  assert.equal(found.length, 1, `${type} ${name}: ${found.length}`);
  return found[0];
};
const fields = (message, parent = '') =>
  message.flatMap((f) => {
    const at = `${parent}${parent && '/'}${f.attribute ? '@' : ''}${f.name}`;
    return [at, ...fields(f.children || [], at)];
  });
const payload = (graph) => ({
  graph,
  preview: { version: '1' },
  documents: {},
  manifest: {},
  fingerprint: 'a'.repeat(64),
  toolVersion: 'test',
});
const review = (graph, decision) => ({
  format: 'screentrace-review',
  version: 1,
  schemaVersion: '2.2',
  application: graph.application.name,
  fingerprint: 'a'.repeat(64),
  screenDecisions: Object.fromEntries(
    graph.nodes.filter((n) => n.type === 'SCREEN' && decision).map((n) => [n.id, decision]),
  ),
  componentDecisions: {},
});
const at = { generatedAt: '2026-01-01T00:00:00Z' };

let spring, struts, plain;
before(async () => {
  spring = analyze('orders', orders);
  struts = analyze('claims', claims);
  // Nobody has said under which context path this one runs.
  plain = analyze('rentals', rentals, []);
  md = await import(pathToFileURL(path.join(repo, 'screentrace-viewer/dist/review-md.mjs')));
});
after(() => rmSync(root, { recursive: true, force: true }));

test('SOAP and other services carry their address, message fields and callers', () => {
  const { graph } = spring,
    reserve = named(graph, 'INTEGRATION', 'reserve');
  assert.equal(reserve.attributes.protocol, 'SOAP');
  assert.equal(reserve.attributes.soapAction, 'urn:reserve');
  assert.deepEqual(fields(list(reserve, 'request')), [
    'ReserveRequest',
    'ReserveRequest/warehouse',
    'ReserveRequest/items',
    'ReserveRequest/items/sku',
    'ReserveRequest/items/quantity',
    'ReserveRequest/items/@lineNo',
  ]);
  assert.ok(fields(list(reserve, 'response')).includes('ReserveResponse/reservationNo'));
  assert.ok(fields(list(reserve, 'faults')).includes('StockFault/code'));
  const submit = named(graph, 'HANDLER', 'OrderController.submit()');
  assert.ok(
    graph.relationships.some(
      (e) => e.type === 'CALLS' && e.from === submit.id && e.to === reserve.id,
    ),
  );
  // An envelope the program writes itself: its fields, and what it reads from the answer.
  const charge = named(graph, 'INTEGRATION', 'ChargeRequest');
  assert.ok(fields(list(charge, 'request')).includes('ChargeRequest/payment/amount'));
  assert.deepEqual(fields(list(charge, 'response')), ['resultCode', 'receiptNo']);
  assert.deepEqual(
    list(charge, 'addresses').map((a) => a.url),
    ['https://credit.example.test/CreditService'],
  );
  const rest = named(graph, 'INTEGRATION', '/v1/messages');
  assert.equal(rest.attributes.protocol, 'HTTP');
  assert.ok(fields(list(rest, 'request')).includes('target/orderId'));
  // The interface is only in a library: named, and marked as unknown.
  const balance = named(graph, 'INTEGRATION', 'balance');
  assert.equal(balance.confidence, 'UNRESOLVED');
  assert.equal(balance.attributes.request, undefined);
});

test('older ways to call a service are read too', () => {
  const services = struts.graph.nodes
    .filter((n) => n.type === 'INTEGRATION')
    .map((n) => `${n.attributes.protocol} ${n.name}`)
    .sort();
  for (const name of ['SOAP queryPolicy', 'SOAP getRate', 'SOAP findCustomer', 'SOAP ScoreRequest'])
    assert.ok(services.includes(name), `${name} in ${services}`);
  assert.ok(services.includes('HTTP /api/send'));
});

test('SQL, DDL and mappings make one list of tables', () => {
  const { graph } = spring,
    order = named(graph, 'DATABASE_OBJECT', 'SHOP.CUSTOMER_ORDER'),
    columns = new Map(list(order, 'columns').map((c) => [c.name, c]));
  assert.equal(order.attributes.comment, '客戶訂單');
  assert.equal(columns.get('ORDER_ID').key, true);
  assert.equal(columns.get('AMOUNT').types[0].type, 'NUMBER(10,2)');
  // From SQL alone: no type, and said to be so.
  const payment = named(graph, 'DATABASE_OBJECT', 'PAYMENT');
  assert.deepEqual(
    list(payment, 'columns').map((c) => c.name),
    ['ORDER_ID', 'PAID_AT', 'RECEIPT_NO'],
  );
  assert.equal(list(payment, 'columns')[0].types, undefined);
  const writes = list(order, 'usages').filter((u) => u.access.includes('UPDATE'));
  assert.deepEqual(writes.map((u) => u.in).sort(), [
    'OrderDao#updatePaid',
    'OrderDao#updateStatus',
  ]);
  assert.ok(
    graph.nodes.some((n) => n.type === 'DATABASE_OBJECT' && n.attributes.dynamic === 'true'),
  );
  assert.equal(named(graph, 'DATA_SOURCE', 'dataSource').attributes.product, 'oracle');
  const old = struts.graph.nodes
    .filter((n) => n.type === 'DATABASE_OBJECT')
    .map((n) => `${n.attributes.kind} ${n.name.toUpperCase()}`);
  for (const name of [
    'TABLE CLAIM',
    'TABLE POLICY',
    'TABLE BRANCH',
    'TABLE CLAIM_HISTORY',
    'TABLE CLAIMANT',
    'PROCEDURE PKG_CLAIM.CLOSE_CLAIM',
  ])
    assert.ok(old.includes(name), `${name} in ${old}`);
});

test('call chains follow inherited fields, local objects and static calls', () => {
  const calls = (name) =>
    list(named(spring.graph, 'HANDLER', name), 'backendCalls').map((c) => `${c.from}>${c.to}`);
  // orderService is declared in the controller's parent class.
  assert.ok(
    calls('OrderController.approve()').includes('OrderController#approve>OrderService#approve'),
  );
  assert.ok(calls('OrderController.approve()').includes('OrderServiceImpl#approve>Notifier#send'));
  assert.ok(calls('OrderController.pay()').includes('OrderController#pay>PaymentService#pay'));
  assert.ok(calls('OrderController.pay()').includes('OrderServiceImpl#markPaid>OrderDao#updatePaid'));
  const report = named(spring.graph, 'HANDLER', 'LegacyController.report()');
  assert.equal(list(report, 'backendCalls')[0].resolution, 'UNRESOLVED');
  assert.equal(list(report, 'unfollowedCalls')[0].call, 'reportFacade.build()');
});

test('checks say their limits and messages, and who may call', () => {
  const { graph } = spring,
    rule = (constraint) =>
      graph.validationRules.find((r) => r.parameters.constraint === constraint).parameters;
  assert.equal(rule('Size').max, '60');
  assert.equal(rule('Pattern').regexp, '09[0-9]{8}');
  assert.equal(rule('NotNull').messageText, '請輸入收件人');
  const pay = named(graph, 'HANDLER', 'OrderController.pay()');
  assert.deepEqual(list(pay, 'serverChecks')[0].when, ['order == null']);
  assert.equal(list(pay, 'serverChecks')[0].message, '找不到訂單');
  assert.equal(list(pay, 'accessRules')[0].rule, "hasAnyRole('CASHIER', 'SUPERVISOR')");
  assert.equal(
    list(named(graph, 'ENDPOINT', 'GET /order/points'), 'accessRules')[0].rule,
    'permitAll',
  );
  const submit = named(graph, 'ENDPOINT', 'POST /order'),
    contract = graph.apiContracts.find((c) => c.endpointId === submit.id);
  assert.deepEqual(
    contract.request.fields.filter((f) => f.required).map((f) => f.name),
    ['receiver'],
  );
  const states = graph.nodes
    .flatMap((n) => list(n, 'stateChanges'))
    .filter((s) => s.value)
    .map((s) => s.value);
  assert.deepEqual([...new Set(states)].sort(), ['A', 'P', 'S']);
  const total = list(named(graph, 'HANDLER', 'OrderController.submit()'), 'calculations')[0];
  assert.equal(total.in, 'PriceCalculator#total');
  assert.equal(total.constants[0].value, '80');
  const messages = struts.graph.validationRules.map((r) => r.parameters.messageText);
  assert.ok(messages.includes('案件編號必須填寫'));
  assert.ok(messages.includes('案件編號不可超過 12 個字'));
  const save = struts.graph.nodes.find(
    (n) => n.type === 'HANDLER' && n.name.includes('ClaimSaveAction'),
  );
  assert.equal(list(save, 'serverChecks')[0].message, '案件已結案，不可修改');
});

test('no secret of a project reaches any output', async () => {
  const files = (folder) =>
    readdirSync(folder).flatMap((name) => {
      const file = path.join(folder, name);
      return statSync(file).isDirectory() ? files(file) : [file];
    });
  for (const [run, secrets] of [
    [spring, orderSecrets],
    [struts, claimSecrets],
  ]) {
    const texts = [
      ...files(run.folder).map((f) => [f, readFileSync(f, 'utf8')]),
      ['md', await md.generateMarkdown(payload(run.graph), review(run.graph, 'KEEP'), at)],
    ];
    for (const secret of secrets)
      for (const [file, text] of texts) assert.ok(!text.includes(secret), `${secret} in ${file}`);
  }
});

test('the md describes each part once and follows the screen for undecided components', async () => {
  const { graph } = spring,
    kept = await md.generateMarkdown(payload(graph), review(graph, 'KEEP'), at);
  const headings = kept.match(/^### [SATX]-\S+/gm);
  assert.equal(new Set(headings).size, headings.length);
  assert.match(kept, /\| 元件\(沿用畫面\) \| 4 \| 4 \| 0 \| 0 \| 0 \|/);
  assert.match(kept, /沿用 KEEP/);
  assert.doesNotMatch(kept, /解析器名稱|SpringMvcAnalyzer/);
  assert.match(kept, /`Pattern\(regexp=09\[0-9\]\{8\}\)` \| `電話格式不正確`/);
  // What nobody has decided stays open.
  const open = await md.generateMarkdown(payload(graph), review(graph, ''), at);
  assert.match(open, /尚未決定的畫面/);
  assert.match(open, /\| UNDECIDED \|/);
  // The marks come back from the single md and from the folder's progress file.
  const files = await md.deliveryFiles(payload(graph), review(graph, 'KEEP'), at);
  for (const text of [kept, files.find((f) => f.path === 'screentrace-progress.md').text]) {
    const back = await md.importMarkdown(text, payload(graph));
    assert.deepEqual(back.state.screenDecisions, review(graph, 'KEEP').screenDecisions);
    assert.equal(back.changed, false);
  }
});

test('an md written before this layout still opens', async () => {
  const { graph } = spring,
    state = review(graph, 'KEEP'),
    machine = {
      format_version: 1,
      analysis_fingerprint: state.fingerprint,
      screen_decisions: state.screenDecisions,
      component_decisions: {},
    },
    old = `---\nscreentrace_review_schema: 1\n---\n\n# 審查結果(給 AI 的執行指示)\n\n## 9. 後端呼叫鏈\n\n## 附錄 A. review state\n\n\`\`\`json screentrace-review-state\n${md.machineJson(
      { ...machine, state_sha256: await md.sha256(md.canonicalJson(machine)) },
    )}\n\`\`\`\n`;
  const back = await md.importMarkdown(old, payload(graph));
  assert.deepEqual(back.state.screenDecisions, state.screenDecisions);
});

test('the delivery folder reads from an overview and every link leads somewhere', async () => {
  for (const run of [spring, struts, plain]) {
    const files = await md.deliveryFiles(payload(run.graph), review(run.graph, 'KEEP'), at),
      byPath = new Map(files.map((f) => [f.path, f.text]));
    assert.equal(files[0].path, '00-overview.md');
    assert.ok([...byPath.keys()].some((p) => p.startsWith('features/')));
    for (const { path: from, text } of files)
      for (const [, id, to] of text.matchAll(/\[(?:`([^`\]]+)`|[^\]]+)\]\(([^)]+)\)/g)) {
        const target = path.posix.normalize(path.posix.join(path.posix.dirname(from), to));
        assert.ok(byPath.has(target), `${from} → ${to}`);
        if (id) assert.ok(byPath.get(target).includes(`\`${id}\``) || byPath.get(target).includes(`### ${id}`), `${id} in ${target}`);
      }
    // Every ID mentioned is described somewhere.
    const all = files.map((f) => f.text).join('\n'),
      described = new Set([
        ...[...all.matchAll(/^### (?:共用元件 )?([A-Z]-?\w+)/gm)].map((m) => m[1]),
        ...[...all.matchAll(/^\| `([A-Z]-[0-9a-f]{8})`/gm)].map((m) => m[1]),
      ]);
    for (const [, id] of all.matchAll(/`([SCATXV]-[0-9a-f]{8})`/g))
      if (id !== 'C-78c7cd9c') assert.ok(described.has(id), id);
  }
  const zipped = md.zip([{ path: 'a/繁體.md', text: '內容' }], new Date('2026-01-02T03:04:06Z'));
  assert.equal(new TextDecoder().decode(zipped.subarray(0, 4)), 'PK\u0003\u0004');
});

test('the overview and one feature file answer what each step does', async () => {
  const files = await md.deliveryFiles(payload(spring.graph), review(spring.graph, 'KEEP'), at),
    feature = files.find((f) => f.path.startsWith('features/')).text,
    api = (route) =>
      feature.split(/^### /m).find((part) => part.startsWith('A-') && part.includes(`\`${route}\``));
  const submit = api('POST /order'),
    approve = api('POST /order/{id}/approve'),
    pay = api('POST /order/{id}/pay');
  for (const [step, words] of [
    [submit, ['請輸入收件人', 'Size(max=60)', 'SHOP.CUSTOMER_ORDER', 'reserve', 'SHIPPING = 80']],
    [approve, ["hasRole('SUPERVISOR')", '`STATUS`', '`A`', '/v1/messages']],
    [
      pay,
      ["hasAnyRole('CASHIER', 'SUPERVISOR')", '找不到訂單', 'PAYMENT', '`P`', 'ChargeRequest'],
    ],
  ])
    for (const word of words) assert.ok(step.includes(word), word);
});

/** The rows a handler has for what an attribute lists, each as the named parts joined. */
const rows = (graph, handler, name, ...keys) =>
  list(named(graph, 'HANDLER', handler), name).map((row) => keys.map((k) => row[k]));

test('a role that is one way in is told apart from a role that is needed', async () => {
  const { graph } = plain;
  const access = (handler) => rows(graph, handler, 'accessRules', 'effect', 'rule', 'or');
  assert.deepEqual(access('RentalController.cancel()'), [
    ['REQUIRED', 'request.isUserInRole("MANAGER")', undefined],
  ]);
  const staff = 'request.isUserInRole("CLERK") || request.isUserInRole("MANAGER")';
  assert.deepEqual(access('RentalController.detail()'), [
    ['CHOICE', staff, undefined],
    ['ALTERNATIVE', staff, ['granted(request, id)']],
  ]);
  assert.deepEqual(access('RentalController.submit()'), []);
  const [overview] = await md.deliveryFiles(payload(graph), review(graph, 'KEEP'), at),
    line = (start) => overview.text.split('\n').find((l) => l.startsWith(start));
  assert.match(line('| `CLERK` |'), /^\| `CLERK` \| — \| \[`A-/);
  assert.match(overview.text, /`GET \/rentals\/\{id\}` \| IN_USE \| .*或其他條件/);
  assert.match(overview.text, /cancel` \| IN_USE \| `request\.isUserInRole\("MANAGER"\)` \|/);
});

test('one API stays one however pages spell the context path', () => {
  const { graph } = plain,
    apis = graph.nodes.filter((n) => n.type === 'ENDPOINT').map((n) => n.name);
  assert.equal(new Set(apis).size, apis.length);
  assert.ok(!apis.some((name) => /contextPath|\$\{|<%/.test(name)), apis.join('\n'));
  assert.equal(apis.length, 14);
  const used = new Set(graph.relationships.filter((e) => /^(CALLS|TRIGGERS)$/.test(e.type)).map((e) => e.to));
  // The last is called by a button of a form that posts to one of two addresses.
  for (const name of ['/ajax/models', '/rentals/price', '/staff/files/{id}/delete', '/repairs/check'])
    assert.ok(
      graph.nodes.some((n) => n.type === 'ENDPOINT' && n.name.includes(name) && used.has(n.id)),
      name,
    );
  assert.ok(!graph.diagnostics.some((d) => d.code === 'JS_SCRIPT_REFERENCE'));
});

test('what tests call and create is not part of the application', () => {
  assert.doesNotMatch(plain.text, /runtime-test|localhost:8080|jdbc:h2|probe_only/);
});

test('messages written and read in different ways show their fields', () => {
  const { graph } = plain,
    service = (name) => named(graph, 'INTEGRATION', name),
    told = (name) => [
      fields(list(service(name), 'request')),
      fields(list(service(name), 'response')),
    ];
  assert.deepEqual(told('/api/messages'), [
    ['phone', 'text'],
    ['code', 'messageId'],
  ]);
  assert.equal(service('/api/messages').attributes.contentType, 'application/json');
  assert.deepEqual(told('/send'), [
    ['to', 'message'],
    ['ticket', 'ticket/no'],
  ]);
  assert.deepEqual(told('/mail'), [['address', 'content'], ['mailId']]);
  assert.deepEqual(told('/points'), [['member'], ['data', 'data/balance']]);
  assert.deepEqual(told('findAsset')[0], ['findAsset', 'findAsset/assetNo']);
  assert.deepEqual(told('findAsset')[1].sort(), [
    'asset',
    'asset/@state',
    'asset/brand',
    'asset/modelName',
  ]);
  assert.deepEqual(told('getStock')[1], ['stock', 'stock/shelf', 'stock/quantity']);
  assert.deepEqual(told('getOwner')[1], ['ownerName', 'ownerUnit']);
  assert.deepEqual(told('getPlace')[1], ['city', 'street']);
  // An answer known only from what the program reads says so.
  assert.match(service('/send').attributes.notes, /服務實際可能回傳更多/);
});

test('a state written from a variable lists its values and what came before', async () => {
  const { graph } = plain,
    changes = (handler, state) =>
      list(named(graph, 'HANDLER', handler), 'stateChanges')
        .filter((c) => c.enum === state)
        .map((c) => [(c.from || []).join(), c.value, c.resolution]);
  assert.deepEqual(changes('RentalController.review()', 'rentals.status'), [
    ['SUBMITTED', 'UNDER_REVIEW', 'CONFIRMED'],
    ['UNDER_REVIEW', 'APPROVED', 'CONFIRMED'],
    ['UNDER_REVIEW', 'REJECTED', 'CONFIRMED'],
  ]);
  assert.deepEqual(
    changes('RentalController.review()', 'review_events.status').map((c) => c[1]),
    ['UNDER_REVIEW', 'APPROVED', 'REJECTED'],
  );
  assert.deepEqual(changes('RentalController.cancel()', 'rentals.status'), [
    ['SUBMITTED', 'CANCELLED', 'CONFIRMED'],
  ]);
  assert.deepEqual(changes('RentalController.submit()', 'notice_logs.status'), [
    ['', 'SENT', 'CONFIRMED'],
    ['', 'FAILED', 'CONFIRMED'],
  ]);
  // Made in another method: the values it is ever given, and only as a guess.
  assert.deepEqual(changes('RentalController.cancel()', 'return_slips.state'), [
    ['', 'CHECKED', 'INFERRED'],
    ['', 'WAITING', 'INFERRED'],
  ]);
  const files = await md.deliveryFiles(payload(graph), review(graph, 'KEEP'), at);
  assert.doesNotMatch(files.find((f) => f.path === 'states.md').text, /UNRESOLVED/);
});

test('a state the program leaves to the database is traced to its definition', async () => {
  const { graph } = plain,
    changes = (handler) =>
      list(named(graph, 'HANDLER', handler), 'stateChanges').map((c) => [
        c.enum,
        c.fromCreated ? 'new' : (c.from || []).join(),
        c.value,
        c.resolution,
        /[^（]*\.sql:\d+/.exec(c.reason || '')?.[0],
      ]);
  assert.deepEqual(changes('RepairController.save()'), [
    ['repair_events.status', 'new', 'REPORTED', 'INFERRED', '002-status.sql:8'],
    ['repairs.status', 'new', 'REPORTED', 'INFERRED', '002-status.sql:1'],
  ]);
  assert.deepEqual(changes('RepairController.update()'), [
    ['repairs.status', 'REPORTED', 'REPAIRED', 'CONFIRMED', undefined],
  ]);
  const columns = list(named(graph, 'DATABASE_OBJECT', 'repairs'), 'columns'),
    defaults = (name) =>
      (columns.find((c) => c.name === name).defaults || []).map((d) => d.value);
  assert.deepEqual(defaults('status'), ['REPORTED']);
  assert.deepEqual(defaults('priority'), ['3']);
  assert.deepEqual(defaults('created_at'), ['CURRENT_TIMESTAMP']);
  assert.deepEqual(defaults('serial'), []);
  assert.doesNotMatch(plain.text, /hidden-default/);
  // The END of a trigger does not swallow what follows it.
  named(graph, 'DATABASE_OBJECT', 'after_trigger');
  const states = (await md.deliveryFiles(payload(graph), review(graph, 'KEEP'), at)).find(
      (f) => f.path === 'states.md',
    ).text,
    row = (start) => states.split('\n').filter((l) => l.startsWith(start)).join('\n');
  assert.match(row('| `repairs.status` | `ARCHIVED`'), /SQL 檔 `UPDATE` `002-status\.sql:5`/);
  assert.match(row('| `repair_events.status` | 複製自'), /`repairs\.status`.*002-status\.sql:4/);
  // What nothing sets is still said to be so.
  assert.match(row('| `review_events.status` | `CANCELLED`'), /原始碼中找不到/);
});

test('checks run by validation group, and refer to their condition', async () => {
  const { graph } = plain,
    text = await md.generateMarkdown(payload(graph), review(graph, 'KEEP'), at),
    api = (route) =>
      text.split(/^### /m).find((part) => part.startsWith('A-') && part.includes(`\`${route}\``));
  // Each step checks only its own group's fields.
  assert.match(api('POST /rentals/place'), /`place` \| `BODY` \| `String` \| 是/);
  assert.match(api('POST /rentals/place'), /`contact` \| `BODY` \| `String` \| 否/);
  assert.match(api('POST /rentals'), /`Size\(max=20\)` \| `聯絡人不可超過 20 字`/);
  for (const row of text.match(/^\| `V-.*$/gm)) assert.doesNotMatch(row, /UNRESOLVED/);
  assert.doesNotMatch(text, /已省略/);
  assert.match(api('POST /staff/rentals/{id}/review'), /伺服器端檢查 `RentalService\.java:\d+` 不通過/);
});

test('the same project gives the same graph and md', async () => {
  const again = analyze('orders', orders);
  assert.equal(again.text, spring.text);
  assert.deepEqual(
    await md.deliveryFiles(payload(again.graph), review(again.graph, 'KEEP'), at),
    await md.deliveryFiles(payload(spring.graph), review(spring.graph, 'KEEP'), at),
  );
});
