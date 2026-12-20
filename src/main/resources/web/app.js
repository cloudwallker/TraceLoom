(() => {
  'use strict';

  const el = id => document.getElementById(id);
  const number = value => Number(value).toLocaleString('en-US');
  const ms = us => (us / 1000).toFixed(3) + ' ms';
  const iso = stamp => new Date(stamp).toISOString();
  const dateTime = stamp => iso(stamp).slice(0, -1).replace('T', ' ');
  const types = ['INFO', 'WARN', 'ERROR', 'DEBUG'];
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
  const colors = {INFO: 'info', WARN: 'warn', ERROR: 'error', DEBUG: 'debug'};
  let stats;
  let request;
  let activeTrace;
  let previous;
  let lastSearch;
  let timelineObserver;
  let limit = 50;

  // Logs can contain arbitrary strings. Use text nodes even for the error response.
  function node(tag, text, css) {
    const item = document.createElement(tag);
    if (css) item.className = css;
    if (text != null) item.textContent = text;
    return item;
  }

  function fields(target, pairs) {
    target.replaceChildren();
    for (const [name, value] of pairs) {
      target.append(node('dt', name), node('dd', value ?? '—'));
    }
  }

  function bytes(size) {
    let i = 0;
    while (size >= 1024 && i < units.length - 1) {
      size /= 1024;
      i++;
    }
    return size.toFixed(i ? 2 : 0) + ' ' + units[i];
  }

  async function get(path, signal) {
    const response = await fetch(path, { signal, cache: 'no-store' });
    const body = await response.json();
    if (!response.ok || body.error) throw new Error(body.error || '服务返回 ' + response.status);
    return body;
  }

  function failure(error) {
    el('error').hidden = false;
    el('reason').textContent = '检索失败 · ' + error.message;
    el('data').hidden = true;
  }

  async function init() {
    el('connection').textContent = '正在连接';
    el('error').hidden = true;
    try {
      const s = await get('/api/stats');
      for (const id of ['service', 'level']) {
        const select = el(id);
        select.length = 1;
        for (const label of s[id + 's']) select.add(new Option(label, label));
      }
      el('connection').textContent = '已索引 ' + number(s.count) + ' 条';
      el('connection').classList.add('ready');
      fields(el('statsList'), [
        ['数据来源', s.source === 'synthetic' ? '合成电商微服务日志' : '导入日志文件'],
        ['日志总数', number(s.count)],
        ['索引数组', bytes(s.indexBytes) + '（时间、偏移和行号，不含词典及原始日志）'],
        ['构建耗时', number(s.buildMs) + ' ms'],
        ['最早 UTC', s.count ? dateTime(s.minTime) : '—'],
        ['最新 UTC', s.count ? dateTime(s.maxTime) : '—'],
        ['服务', s.services.join(' · ') || '—'],
        ['日志级别', s.levels.join(' · ') || '—']
      ]);
      stats = s;
      el('statsOpen').disabled = el('submit').disabled = false;
      await search();
    } catch (error) {
      el('connection').textContent = '索引不可用';
      failure(error);
    }
  }

  function setRange(start, end) {
    el('from').value = iso(start).slice(0, -1);
    el('to').value = iso(end).slice(0, -1);
  }

  function periodChanged() {
    const custom = el('period').value === 'custom';
    el('custom').hidden = !custom;
    if (custom && stats && !el('from').value) setRange(stats.minTime, stats.maxTime + 1);
    if (!custom) search();
  }

  function times() {
    const end = stats.maxTime + 1;
    const period = el('period').value;
    if (period === 'custom') {
      const from = el('from').valueAsNumber;
      const to = el('to').valueAsNumber;
      if (!(from < to)) throw new Error('请输入完整的 UTC 时间，结束时间应晚于起始时间');
      return [from, to];
    }
    return [period ? Math.max(stats.minTime, end - Number(period) * 60000) : stats.minTime, end];
  }

  function snapshot() {
    const state = {};
    for (const id of ['q', 'service', 'level', 'period', 'from', 'to']) state[id] = el(id).value;
    return state;
  }

  function restore(state) {
    for (const id of ['q', 'service', 'level', 'period', 'from', 'to']) el(id).value = state[id] ?? '';
    el('custom').hidden = state.period !== 'custom';
  }

  function clearTrace() {
    previous = null;
    el('trail').hidden = true;
  }

  function levelKey(level, text) {
    const item = node('span', null, 'legendItem');
    item.append(node('i', null, colors[level]), document.createTextNode(text));
    return item;
  }

  function tick(stamp, span) {
    const text = dateTime(stamp);
    if (span < 1000) return text.slice(11);
    if (span <= 60000) return text.slice(11, 19);
    if (span <= 86400000) return text.slice(11, 16);
    if (span <= 7 * 86400000) return text.slice(5, 16);
    return text.slice(0, 10);
  }

  function drawChart(buckets, from, to) {
    const bars = el('bars'), axis = el('axis'), ticks = el('ticks');
    const tip = el('tooltip');
    tip.hidden = true;
    bars.replaceChildren();
    axis.replaceChildren();
    ticks.replaceChildren();
    el('legend').replaceChildren(...types.map(type => levelKey(type, type)));
    const duration = to - from;
    const rangeLabel = dateTime(from) + ' 至 ' + dateTime(to - 1) + ' UTC';
    el('range').textContent = duration > 86400000
      ? dateTime(from).slice(0, 16) + ' – ' + dateTime(to - 1).slice(0, 16) + ' UTC'
      : dateTime(from).slice(0, 10) + '  ' + tick(from, duration) + ' – ' + tick(to - 1, duration) + ' UTC';
    el('range').title = rangeLabel;

    const totals = buckets.map(b => types.reduce((sum, name) => sum + (b[name] || 0), 0));
    const max = Math.max(1, ...totals);
    const scale = 10 ** Math.floor(Math.log10(max));
    const cap = Math.ceil(max / scale * 4) * scale / 4;
    const intervals = Math.min(3, Math.floor(cap));
    for (let i = 0; i <= intervals; i++) {
      const y = i / intervals;
      const label = node('span', number(Math.round(cap * y)));
      label.style.bottom = 100 * y + '%';
      axis.append(label);
    }
    for (let i = 0; i <= 6; i++) {
      const stamp = Math.min(to - 1, from + Math.floor(duration * i / 6));
      ticks.append(node('span', tick(stamp, duration)));
    }
    buckets.forEach((bucket, i) => {
      const start = bucket.start;
      const end = buckets[i + 1]?.start ?? to;
      const count = totals[i];
      const item = node('button', null, 'bar');
      item.type = 'button';
      const parts = types.map(type => type + ' ' + number(bucket[type] || 0));
      const label = tick(start, duration) + ' – ' + tick(Math.max(start, end - 1), duration);
      item.setAttribute('aria-label', [label + ' UTC', ...parts].join('，'));
      item.disabled = count === 0 || start >= end || duration === 1;
      for (const type of types) {
        if (!bucket[type]) continue;
        const part = node('i', null, colors[type]);
        part.style.height = 100 * bucket[type] / cap + '%';
        item.append(part);
      }
      function show() {
        tip.replaceChildren(node('b', label + ' UTC'), ...parts.map((part, n) => levelKey(types[n], part)));
        tip.hidden = false;
        const center = bars.offsetLeft + item.offsetLeft + item.offsetWidth / 2;
        const left = center + tip.offsetWidth + 14 < el('graph').clientWidth
          ? center + 12 : center - tip.offsetWidth - 12;
        tip.style.left = Math.max(0, left) + 'px';
      }
      item.onmouseenter = item.onfocus = show;
      item.onmouseleave = item.onblur = () => { tip.hidden = true; };
      item.onclick = () => {
        setRange(start, end);
        el('period').value = 'custom';
        el('custom').hidden = false;
        search();
      };
      bars.append(item);
    });
  }

  function drawTrace(hits) {
    const lanes = el('lanes');
    lanes.replaceChildren();
    const events = [...hits].sort((a, b) => a.timestamp - b.timestamp);
    el('range').textContent = events.length ? '起点 ' + dateTime(events[0].timestamp) + ' UTC' : '';
    el('traceNote').textContent = events.length
      ? '仅绘制返回的最近 ' + number(events.length) + ' 条日志。偏移量按最早一条的事件时间计算，不代表请求耗时。'
      : '当前条件下没有可展示的追踪事件。';
    if (!events.length) return;

    const start = events[0].timestamp;
    const span = events[events.length - 1].timestamp - start;
    const groups = new Map();
    for (const hit of events) {
      if (!groups.has(hit.service)) groups.set(hit.service, []);
      groups.get(hit.service).push(hit);
    }
    const tracks = [];
    for (const [service, entries] of groups) {
      const name = node('span', service, 'laneName');
      name.title = service;
      const track = node('div', null, 'lane');
      const points = entries.map(hit => {
        const offset = hit.timestamp - start;
        const level = Object.hasOwn(colors, hit.level) ? colors[hit.level] : 'info';
        const point = node('button', null, 'event ' + level);
        const label = '+' + number(offset) + ' ms';
        point.title = [service, label, hit.level, dateTime(hit.timestamp) + ' UTC', hit.message].join(' · ');
        point.setAttribute('aria-label', point.title);
        point.onclick = () => details(hit);
        point.style.left = (span ? offset * 100 / span : 0) + '%';
        const caption = node('span', label);
        point.append(caption);
        track.append(point);
        return {point, caption, offset};
      });
      tracks.push({track, points});
      lanes.append(name, track);
    }
    const axis = node('div', null, 'eventAxis');
    lanes.append(node('span', '偏移 (ms)', 'axisUnit'), axis);

    // Keep the exact x position. Coincident points use separate rows, even on small screens.
    let lastWidth = -1;
    function layout() {
      const width = axis.clientWidth;
      if (!width || width === lastWidth) return;
      lastWidth = width;
      for (const {track, points} of tracks) {
        const ends = [];
        const placed = [];
        for (const {point, caption, offset} of points) {
          const x = span ? offset * width / span : 0;
          let row = ends.findIndex(end => x - end >= 30);
          if (row < 0) row = ends.length;
          ends[row] = x;
          point.style.top = 30 * row + 'px';
          placed.push({x, row, caption, offset});
        }
        track.style.height = 30 * ends.length + 'px';
        // Hide a caption if it would obscure a neighbour. The button keeps its full accessible name.
        const edges = new Map();
        for (const {x, row, caption, offset} of placed) {
          const extent = 22 + (number(offset).length + 4) * 7;
          const next = placed.find(p => p.row === row && p.x > x);
          const right = (next ? next.x - 14 : width + 12) - x;
          const left = x - (edges.get(row) ?? -12);
          caption.hidden = right < extent && left < extent;
          caption.classList.toggle('before', right < extent);
          edges.set(row, x + (right >= extent ? extent : 14));
        }
      }
      axis.replaceChildren();
      const stepWidth = Math.max(60, 10 * number(span).length);
      const divisions = Math.min(6, span, Math.max(1, Math.floor(width / stepWidth)));
      for (let i = 0; i <= divisions; i++) {
        const value = divisions ? Math.round(i * span / divisions) : 0;
        const label = node('span', number(value));
        label.style.left = (span ? 100 * value / span : 0) + '%';
        axis.append(label);
      }
    }
    layout();
    timelineObserver = new ResizeObserver(layout);
    timelineObserver.observe(axis);
  }

  function details(hit) {
    fields(el('detailsList'), [
      ['日志 ID', hit.id], ['时间 UTC', dateTime(hit.timestamp)],
      ['级别', hit.level], ['服务', hit.service], ['Trace ID', hit.traceId]
    ]);
    el('message').textContent = hit.message;
    activeTrace = hit.traceId;
    el('trace').disabled = !activeTrace;
    el('details').showModal();
  }

  function renderRows(result) {
    const list = el('rows');
    list.replaceChildren();
    for (const hit of result.hits) {
      const row = node('button', null, 'columns record');
      row.type = 'button';
      const time = node('time', dateTime(hit.timestamp).slice(5));
      time.dateTime = iso(hit.timestamp);
      const badge = node('span', hit.level, 'badge ' + (Object.hasOwn(colors, hit.level) ? colors[hit.level] : ''));
      const service = node('span', hit.service, 'service');
      const message = node('span', hit.message, 'message');
      const trace = node('span', hit.traceId || '—', 'trace');
      for (const field of [time, service, message, trace]) field.title = field.textContent;
      row.append(time, badge, service, message, trace, node('span', null, 'chevron'));
      row.onclick = () => details(hit);
      list.append(row);
    }
    if (!result.hits.length) list.append(node('p', '没有匹配的日志，请尝试其他关键词或放宽筛选条件。', 'empty'));
    el('shown').textContent = '显示 ' + number(result.hits.length) + ' / ' + number(result.total) + ' 条';
    if (limit === 200 && result.total > limit) el('shown').textContent += ' · 已达上限，请缩小范围';
    el('more').hidden = result.total <= result.hits.length || limit >= 200;
  }

  function render(result, from, to, query) {
    el('data').hidden = false;
    el('count').textContent = number(result.total) + ' 条';
    el('examined').textContent = number(result.examined);
    el('elapsed').textContent = ms(result.elapsedMicros);
    const ranking = el('topServices');
    ranking.replaceChildren();
    ranking.hidden = !result.topServices?.length;
    if (!ranking.hidden) {
      ranking.append(node('span', '命中最多的服务', 'muted'));
      for (const {service, total, errors} of result.topServices) {
        const button = node('button', service + ' · ' + number(total) + ' 条');
        if (errors) button.append(node('span', number(errors) + ' 错误', 'errorCount'));
        button.onclick = () => {
          restore(query);
          el('service').value = service;
          search();
        };
        ranking.append(button);
      }
    }
    const scan = result.scan;
    el('compareRow').hidden = !scan;
    if (scan) {
      el('scanned').textContent = number(scan.examined);
      el('scanTime').textContent = ms(scan.elapsedMicros);
      el('equal').classList.toggle('unequal', !scan.equal);
      el('equal').textContent = scan.equal ? '结果一致' : '结果不一致 · 扫描命中 ' + number(scan.total);
      el('ratio').textContent = scan.equal && result.elapsedMicros > 0
        ? '扫描 / 索引耗时 ' + (scan.elapsedMicros / result.elapsedMicros).toFixed(2) + '×' : '';
    }
    const exact = query.q.startsWith('trace:');
    timelineObserver?.disconnect();
    el('graph').hidden = exact;
    el('timeline').hidden = !exact;
    el('plotLabel').textContent = exact ? '事件时间线' : '命中趋势';
    if (exact) {
      previous = previous || lastSearch;
      el('trailLabel').textContent = '追踪 ' + query.q.slice(6).split(/\s/, 1)[0];
      el('trail').hidden = !previous;
      el('legend').replaceChildren(...types.map(type => levelKey(type, type)));
      drawTrace(result.hits);
    } else {
      lastSearch = query;
      clearTrace();
      drawChart(result.histogram, from, to);
    }
    renderRows(result);
  }

  async function search(nextLimit = 50) {
    if (!stats) return;
    request?.abort();
    const current = new AbortController();
    request = current;
    el('error').hidden = true;
    el('data').setAttribute('aria-busy', 'true');
    el('submit').disabled = true;
    try {
      const [from, to] = times();
      const query = snapshot();
      query.q = query.q.trim();
      const params = new URLSearchParams({
        q: query.q, service: query.service, level: query.level,
        from, to, limit: nextLimit, compare: el('compare').checked,
        histogram: !query.q.startsWith('trace:')
      });
      if (!query.service && !query.q.startsWith('trace:')) params.set('topServices', '5');
      const result = await get('/api/search?' + params, current.signal);
      if (current.signal.aborted) return;
      limit = nextLimit;
      render(result, from, to, query);
    } catch (error) {
      if (!current.signal.aborted) failure(error);
    } finally {
      if (request === current) {
        el('submit').disabled = false;
        el('data').setAttribute('aria-busy', 'false');
      }
    }
  }

  el('filters').onsubmit = event => { event.preventDefault(); search(); };
  el('period').onchange = periodChanged;
  el('q').oninput = clearTrace;
  el('clear').onclick = () => { clearTrace(); restore({}); search(); };
  el('retry').onclick = () => stats ? search() : init();
  el('statsOpen').onclick = () => el('stats').showModal();
  el('more').onclick = () => search(limit + 50);
  el('trace').onclick = () => {
    el('details').close();
    previous = previous || snapshot();
    restore({q: 'trace:' + activeTrace});
    el('trailLabel').textContent = '追踪 ' + activeTrace;
    el('trail').hidden = false;
    search();
  };
  el('back').onclick = () => { restore(previous); clearTrace(); search(); };
  for (const id of ['service', 'level', 'compare']) el(id).onchange = () => search();
  for (const button of document.querySelectorAll('[data-query]')) {
    button.onclick = () => {
      clearTrace();
      el('q').value = button.textContent;
      search();
    };
  }
  for (const button of document.querySelectorAll('[data-close]')) button.onclick = () => button.closest('dialog').close();
  for (const dialog of document.querySelectorAll('dialog')) {
    dialog.onclick = event => {
      if (event.target !== dialog) return;
      const rect = dialog.getBoundingClientRect();
      if (event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom) {
        dialog.close();
      }
    };
  }
  document.addEventListener('keydown', event => {
    if (event.key !== '/' || event.metaKey || event.ctrlKey || event.altKey ||
      event.target.matches('input,select,textarea') || document.querySelector('dialog[open]')) return;
    event.preventDefault();
    el('q').focus();
  });

  init();
})();
