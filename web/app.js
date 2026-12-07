const byId = (id) => document.getElementById(id);
const form = byId('run');
const metrics = byId('metrics');
const status = byId('status');
const results = byId('results');
const clock = byId('clock');
const gate = byId('gate');
const delay = byId('delay');
const circuit = byId('circuit');
const restore = byId('example');
const submit = form.querySelector('button[type="submit"]');
const numbers = new Intl.NumberFormat('en');

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function number(value) {
  return Number.isFinite(value) ? numbers.format(value) : '—';
}

function setBusy(busy) {
  submit.disabled = busy;
  restore.disabled = busy;
  results.setAttribute('aria-busy', busy);
}

function showStatus(message, error = false) {
  status.textContent = message;
  status.dataset.error = String(error);
}

function metric(label, value, violated = false) {
  const card = element('article', undefined, 'stat');
  card.append(element('span', label), element('strong', value, violated ? 'violation' : ''));
  return card;
}

function renderTrace(label, run, period, scale) {
  const trace = element('section', undefined, 'trace');
  trace.append(element('h3', label));
  const path = element('ol');
  for (const id of run.criticalPath) {
    const item = element('li');
    item.append(element('span', id));
    path.append(item);
  }
  trace.append(path);
  const meter = element('meter');
  meter.max = scale;
  meter.value = run.criticalDelay;
  meter.setAttribute('aria-label', `${label} delay against clock period`);
  trace.append(meter, element('small', `${number(run.criticalDelay)} ps path · ${number(period)} ps clock period`));
  return trace;
}

function render(report, period) {
  const { baseline, candidate } = report;
  const worst = candidate.worstSlack;
  metrics.replaceChildren(
    metric('Baseline path', `${number(baseline.criticalDelay)} ps`),
    metric('Candidate path', `${number(candidate.criticalDelay)} ps`),
    metric('Candidate margin', `${number(worst)} ps`, worst < 0),
  );
  const scale = Math.max(period, baseline.criticalDelay, candidate.criticalDelay);
  byId('path-body').replaceChildren(renderTrace('Baseline', baseline, period, scale), renderTrace('Candidate', candidate, period, scale));
  const original = new Map(baseline.nodes.map((node) => [node.id, node]));
  const rows = candidate.nodes.map((node) => {
    const before = original.get(node.id);
    const row = element('tr');
    if (before.delay !== node.delay) row.className = 'changed';
    const name = element('th', node.id);
    name.scope = 'row';
    row.append(name, element('td', number(node.arrival)), element('td', number(node.required)),
      element('td', number(before.slack), before.slack < 0 ? 'violation' : ''),
      element('td', number(node.slack), node.slack < 0 ? 'violation' : ''));
    return row;
  });
  byId('node-body').replaceChildren(...rows);
  const pathChanged = baseline.criticalPath.join(',') !== candidate.criticalPath.join(',');
  const timing = worst < 0 ? 'The candidate exceeds the clock period.' : 'The candidate meets the clock period.';
  showStatus(pathChanged ? `${timing} The critical path changed.` : timing);
}

function updateGates(selected = gate.value) {
  const ids = new Set();
  for (const line of circuit.value.split(/\r?\n/)) {
    const node = line.match(/^\s*node\s*,\s*([\w.-]+)\s*,\s*\d+\s*$/);
    if (node) ids.add(node[1]);
  }
  gate.replaceChildren(new Option('Compare without a change', ''), ...Array.from(ids, (id) => new Option(id, id)));
  if (ids.has(selected)) gate.value = selected;
  delay.disabled = gate.value === '';
}

async function jsonResponse(request) {
  const response = await request;
  const payload = await response.json();
  if (!response.ok) throw new Error(payload.error || 'The analysis service rejected the request.');
  return payload;
}

async function run() {
  setBusy(true);
  const period = clock.valueAsNumber;
  showStatus('Analyzing timing…');
  try {
    const query = new URLSearchParams({ clock: String(period) });
    if (gate.value) {
      query.set('override', gate.value);
      query.set('delay', String(delay.valueAsNumber));
    }
    const report = await jsonResponse(fetch(`/api/analyze?${query}`, {
      method: 'POST',
      headers: { 'Content-Type': 'text/plain; charset=utf-8' },
      body: circuit.value,
    }));
    render(report, period);
  } catch (error) {
    const retained = metrics.hasChildNodes() ? ' Showing the last successful analysis.' : '';
    showStatus(`${error.message}${retained}`, true);
  } finally {
    setBusy(false);
  }
}

async function example() {
  setBusy(true);
  try {
    const sample = await jsonResponse(fetch('/api/sample'));
    circuit.value = sample.circuit;
    clock.value = sample.clock;
    delay.value = sample.delay;
    byId('format').textContent = sample.format;
    updateGates(sample.gate);
    await run();
  } catch (error) {
    showStatus(error.message, true);
    setBusy(false);
  }
}

form.addEventListener('submit', (event) => {
  event.preventDefault();
  run();
});
circuit.addEventListener('input', () => updateGates());
gate.addEventListener('change', () => { delay.disabled = gate.value === ''; });
restore.addEventListener('click', example);
example();
