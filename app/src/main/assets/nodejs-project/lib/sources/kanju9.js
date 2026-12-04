'use strict';
/**
 * 来源适配器：看剧AI（https://kanju9.com）
 *
 * React/Vite SPA，所有数据走 /v1/* JSON API，请求头需要 HMAC-SHA256 签名：
 *   message = METHOD + "\n" + /path?query + "\n" + timestamp + "\n" + nonce
 *   signature = HMAC-SHA256(secret, message).hex
 * 前端 bundle 里写的是空格分隔，服务端实际接受换行分隔。secret 硬编码在
 * 前端包里，站方改版时可用 APP_KANJU9_SECRET 覆盖，不必改代码。
 *
 * 链路（均已实测）：
 *   搜索：GET /v1/browse/catalog?q=<词>&page=1&limit=20&intent=catalog_search
 *   详情：GET /v1/catalog/<variant_id>          -> { episodes:[{ title, token }] }
 *   线路：GET /v1/playback/resolve/<episode_token>
 *         -> { line_options:[{ playback_source_id, label, url_kind, url,
 *                              resolved, preference_weight }] }
 *   官方线路：POST /v1/playback/resolve-line?view=compact  { ticket }
 *         -> { line:{ url, url_kind } }   （注意成功状态码是 201）
 *
 * 与星辰一致的多线路模式：detail 把每条线路做成一个 group（pid = 线路序号），
 * 每个 group 包含整部剧的分集；resolve(id, pid, epid) 按线路+集数解析真实地址。
 * 直连 m3u8 直接返回；resolve_ticket 线路现场二次解析；mp4 直链也能返回。
 */
const crypto = require('crypto');
const CFG = require('../../config');
const { getText } = require('../http');

const BASE = CFG.KANJU9_BASE;
const SECRET = CFG.KANJU9_SECRET;

const HEADERS = {
  'x-ai-movie-client-name': 'dianyingtiantang-frontend',
  'x-ai-movie-client-version': '1.0.0',
  'x-ai-movie-build-version': '20261129T151827Z-0bd847a53fa2-0bd847a53fa2',
  'x-ai-movie-protocol-version': '2026-07-05.library-v2.playback-v1',
};

const LINE_TTL = 20 * 60 * 1000;
const URL_TTL = 5 * 60 * 1000;
const lineCache = new Map(); // variant_id -> { ts, tokens, lines }
const urlCache = new Map(); // token + ':' + pid -> { ts, url }

function trimCache(map, max) {
  if (map.size <= max) return;
  const oldest = [...map.entries()].sort((a, b) => a[1].ts - b[1].ts).slice(0, map.size - max);
  for (const [k] of oldest) map.delete(k);
}

/** 带签名的 JSON 请求 */
async function api(p, opts = {}) {
  let u;
  try {
    u = new URL(p, BASE);
  } catch (e) {
    throw new Error('看剧AI 地址非法: ' + p);
  }
  const method = opts.method || 'GET';
  const pathAndQuery = u.pathname + u.search;
  const ts = String(Date.now());
  const nonce = crypto.randomBytes(16).toString('hex');
  const message = method + '\n' + pathAndQuery + '\n' + ts + '\n' + nonce;
  const sig = crypto.createHmac('sha256', Buffer.from(SECRET, 'utf8')).update(message, 'utf8').digest('hex');

  const headers = Object.assign({}, HEADERS, {
    'x-ai-movie-timestamp': ts,
    'x-ai-movie-nonce': nonce,
    'x-ai-movie-signature': sig,
    Referer: BASE + '/',
  });
  let body;
  if (opts.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(opts.body);
  }

  const txt = await getText(u.toString(), {
    headers,
    accept: 'application/json',
    method,
    body,
    timeout: 20000,
    retry: 2,
  });
  let data;
  try {
    data = JSON.parse(txt);
  } catch (e) {
    throw new Error('看剧AI 返回的不是 JSON');
  }
  if (data && (data.error || (data.statusCode && data.statusCode >= 400))) {
    throw new Error(data.message || (data.error && data.error.message) || '看剧AI 接口返回异常');
  }
  return data;
}

function noteOf(c) {
  const parts = [];
  if (c.year) parts.push(String(c.year));
  if (c.area && c.area !== '中国大陆') parts.push(c.area);
  if (c.language && c.language !== '国语') parts.push(c.language);
  if (Array.isArray(c.genres)) parts.push(c.genres.slice(0, 2).join('/'));
  if (c.remarks) parts.push(c.remarks);
  return parts.join(' · ');
}

async function search(kw) {
  const path =
    '/v1/browse/catalog?q=' + encodeURIComponent(kw) + '&page=1&limit=20&intent=catalog_search';
  const data = await api(path);
  const cards = (data && data.cards) || [];
  const out = [];
  const seen = new Set();
  for (const c of cards) {
    const id = c.id || c.selected_variant_id || c.default_variant_id;
    if (!id || seen.has(id)) continue;
    seen.add(id);
    const season = (c.seasons || []).find((s) => s.variant_id === id) || {};
    out.push({
      source: 'kanju9',
      id,
      title: c.title || '未命名',
      pic: c.poster_url || '',
      note: noteOf(c),
      actors: Array.isArray(c.actors) ? c.actors.slice(0, 6).join(' / ') : '',
      year: c.year ? String(c.year) : '',
      episodeCount:
        season.available_episode_count ||
        season.episode_count ||
        c.available_episode_count ||
        c.episode_count ||
        0,
    });
  }
  return out;
}

/** 用第一集拿线路清单：线路顺序按权重固定，pid 即清单下标 */
async function fetchLines(id, tokens) {
  if (!tokens.length) return [];
  const data = await api('/v1/playback/resolve/' + encodeURIComponent(tokens[0]));
  const lines = ((data && data.line_options) || []).slice();
  // 直连线路优先、官方 ticket 线路靠后：默认打开时落在稳定的直链上，
  // 官方线路仍然完整列出，用户想用随时可以切过去。
  lines.sort((a, b) => {
    const at = a.url_kind === 'resolve_ticket' ? 1 : 0;
    const bt = b.url_kind === 'resolve_ticket' ? 1 : 0;
    if (at !== bt) return at - bt;
    return (b.preference_weight || 0) - (a.preference_weight || 0);
  });
  return lines;
}

async function loadMeta(id) {
  const hit = lineCache.get(id);
  if (hit && Date.now() - hit.ts < LINE_TTL) return hit;

  const data = await api('/v1/catalog/' + encodeURIComponent(id));
  let eps = Array.isArray(data.episodes) ? data.episodes.slice() : [];
  const pg = data.episode_pagination || {};
  const total = pg.total_count || data.available_episode_count || eps.length;
  let offset = eps.length;
  while (pg.has_more && offset > 0 && offset < total) {
    const more = await api(
      '/v1/catalog/' + encodeURIComponent(id) + '/episodes?offset=' + offset + '&limit=48'
    );
    const list = (more && more.episodes) || [];
    if (!list.length) break;
    eps = eps.concat(list);
    offset = eps.length;
    if (!(more.episode_pagination || {}).has_more) break;
  }
  const tokens = eps.map((e) => e.token).filter(Boolean);
  let lines = [];
  try {
    lines = await fetchLines(id, tokens);
  } catch (e) {
    // 线路清单拿不到时退化成一条「默认线路」，resolve 时按当前集的第一条线路处理
  }
  const entry = { ts: Date.now(), data, eps, tokens, lines };
  lineCache.set(id, entry);
  trimCache(lineCache, 120);
  return entry;
}

async function detail(id) {
  if (!/^av_/.test(String(id))) throw new Error('看剧AI id 非法');
  const m = await loadMeta(id);
  const d = m.data;
  if (!m.eps.length) throw new Error('没有解析到分集，可能已下架');

  const episodes = m.eps.map((e, i) => ({
    epid: i,
    name: e.title || e.key || '第' + (i + 1) + '集',
  }));
  const lines = m.lines.length
    ? m.lines
    : [{ playback_source_id: '', label: '默认线路', preference_weight: 0 }];

  const groups = lines.map((line, i) => ({
    pid: i,
    name: String(i + 1).padStart(2, '0') + '. ' + (line.label || line.provider_name || line.play_from || '线路' + (i + 1)),
    episodes: episodes.map((e) => Object.assign({}, e)),
  }));

  const meta = {};
  if (d.remarks) meta['状态'] = d.remarks;
  if (d.year) meta['年代'] = String(d.year);
  if (d.area) meta['地区'] = d.area;
  if (d.language) meta['语言'] = d.language;
  if (Array.isArray(d.genres) && d.genres.length) meta['类型'] = d.genres.slice(0, 5).join(' / ');
  if (Array.isArray(d.actors) && d.actors.length) meta['主演'] = d.actors.slice(0, 12).join(' / ');
  if (Array.isArray(d.directors) && d.directors.length) meta['导演'] = d.directors.join(' / ');

  return {
    source: 'kanju9',
    id: String(id),
    title: d.title || '未命名',
    pic: d.poster_url || '',
    meta,
    groups,
    url: BASE + '/watch/' + encodeURIComponent(id),
  };
}

/** 按 pid(线路) + epid(集数) 取真实播放地址 */
async function resolve(id, pid, epid) {
  const m = await loadMeta(id);
  const ep = parseInt(epid, 10) || 0;
  const token = m.tokens[ep];
  if (!token) throw new Error('没有这一集的播放地址');

  const lineIdx = parseInt(pid, 10) || 0;
  const wanted = m.lines[lineIdx] || m.lines[0] || {};
  const ck = token + ':' + lineIdx;
  const cached = urlCache.get(ck);
  if (cached && Date.now() - cached.ts < URL_TTL && cached.url) {
    return { m3u8: cached.url, player: '' };
  }

  const data = await api('/v1/playback/resolve/' + encodeURIComponent(token));
  const options = (data && data.line_options) || [];
  let line =
    options.find((x) => x.playback_source_id && x.playback_source_id === wanted.playback_source_id) ||
    options.find(
      (x) => x.provider_id && x.provider_id === wanted.provider_id && x.play_from === wanted.play_from
    ) ||
    options[lineIdx] ||
    wanted;

  // 官方线路：url 是 resolve://ticket，需要再换一次真实地址
  if (line.url_kind === 'resolve_ticket' || /^resolve:\/\//i.test(String(line.url || ''))) {
    const ticket = line.resolve_ticket || String(line.url || '').replace(/^resolve:\/\//i, '');
    if (!ticket) throw new Error('线路票据为空，请换一条线路');
    let d;
    try {
      d = await api('/v1/playback/resolve-line?view=compact', {
        method: 'POST',
        body: { ticket },
      });
    } catch (e) {
      throw new Error('这条官方线路暂时不可用，请换一条线路');
    }
    line = (d && d.line) || {};
  }

  const url = String(line.url || '');
  if (!/^https?:\/\//i.test(url)) throw new Error('线路暂时不可用（' + (line.url_kind || '无地址') + '）');
  urlCache.set(ck, { ts: Date.now(), url });
  trimCache(urlCache, 600);
  return { m3u8: url, player: '' };
}

module.exports = {
  id: 'kanju9',
  name: '看剧AI',
  enabled: CFG.SRC_KANJU9_ENABLED,
  search,
  detail,
  resolve,
  _api: api,
};
