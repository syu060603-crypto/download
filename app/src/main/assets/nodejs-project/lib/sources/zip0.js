'use strict';
/**
 * 来源适配器：ZIP0（https://zip0.com）
 *
 * 这是一个聚合搜索站，本身聚合了 10 个采集源（mdzy/bfzy/lzi 等），并且
 * 对外暴露了公开 API（见 https://zip0.com/.well-known/openapi.json）：
 *
 *   搜索：GET /api/videos/search?query=<词>&page=1&limit=40
 *         -> { success, data:[{title,year,category,area,score,remarks,url,...}] }
 *         其中 url 形如 https://zip0.com/watch?source=mdzy&id=16302&episode=1
 *
 *   详情：GET /watch?source=<src>&id=<vid>&episode=1
 *         页面是 SSR 的，数据直接内嵌在传输流里，可正则提取：
 *           title:"庆余年"  year:"2019"  category:"国产剧"  remarks:"全46集"
 *           poster:"https://...jpg"
 *           episodes:[{name:"第01集",url:"https://.../index.m3u8"}, ...]
 *
 * 多线路模式（与星辰、看剧AI 一致）：
 *   同一部剧在 zip0 里往往有 5~9 个采集源，搜索接口会把它们当成独立条目
 *   返回。这里按「标题 + 年份」合并成一条搜索结果，所有采集源收进同一个
 *   详情里，每条采集源一个 group（pid = 候选源下标），由用户自己选线路。
 *
 *   内部 id 约定："<源:视频id>~<源:视频id>~..."，如
 *   "ruyi:8148~bfzy:68296~ffzy:66696"。只有单个源时就是 "mdzy:16302"，
 *   与旧版本历史记录兼容。
 *
 * 本源不需要沙箱解析脚本：搜索走 JSON API，各线路的分集 m3u8 直接从
 * watch 页面流里抠出来，resolve 只是查缓存。
 */
const CFG = require('../../config');
const { getText } = require('../http');

const BASE = CFG.ZIP0_BASE;

// 单部剧最多展开多少条线路，避免极端情况把详情拖慢
const MAX_LINES = 12;
// 主线出来后，其他线路最多再等这么久；没赶上的先占位，点它时再补
const LINE_GRACE_MS = 2000;

// 线路缓存：'src:vid' -> { ts, data }
const watchCache = new Map();
const watchInflight = new Map();
const WATCH_CACHE_MAX = 200;
const WATCH_TTL = 30 * 60 * 1000;

// 详情缓存：合并后的长 id -> 完整 detail
const detailCache = new Map();
const DETAIL_CACHE_MAX = 120;
const DETAIL_CACHE_TTL = 30 * 60 * 1000;

/** 解析内部 id：支持 "src:id" 与 "src:id~src:id~..." 两种形式 */
function parseCandidates(id) {
  const out = [];
  for (const part of String(id || '').split('~')) {
    const m = /^([A-Za-z0-9_-]+):(\d+)$/.exec(part.trim());
    if (!m) continue;
    const item = { src: m[1].toLowerCase(), vid: m[2] };
    if (!out.some((x) => x.src === item.src && x.vid === item.vid)) out.push(item);
  }
  if (!out.length) throw new Error('zip0 id 格式非法（应为 源:视频id）');
  return out;
}

/** 从 watch 页 SSR 传输流里抠出结构化字段 */
function extractFromWatch(html) {
  function str(key) {
    const m = new RegExp('\\b' + key + ':"([^"]{0,300})"').exec(html);
    return m ? m[1] : '';
  }
  const episodes = [];
  const re = /\{name:"([^"]{1,60})",url:"(https?:\/\/[^"]+?\.(?:m3u8|mp4)[^"]*)"\}/g;
  let m;
  const seen = new Set();
  while ((m = re.exec(html)) !== null) {
    if (seen.has(m[1])) continue;
    seen.add(m[1]);
    episodes.push({ name: m[1], url: m[2] });
  }
  return {
    title: str('title'),
    year: str('year'),
    category: str('category'),
    area: str('area'),
    language: str('language'),
    director: str('director'),
    actors: str('actors') || str('cast'),
    remarks: str('remarks'),
    score: str('score'),
    poster: str('poster'),
    episodes,
  };
}

/** 归一化：去空白/标点、统一小写，用于合并同一部剧的不同采集源 */
function normTitle(s) {
  return String(s || '')
    .toLowerCase()
    .replace(/[\s:：·・'’"“”（）()【】\[\]《》,，。.!！?？]+/g, '');
}

/**
 * 季数感知归一化：在 normTitle 基础上，把阿拉伯数字转成中文数字，
 * 并去掉"第/季/部"——这样「庆余年2」能匹配到「庆余年 第二季」。
 */
function normSeason(s) {
  return normTitle(s)
    .replace(/[0-9]/g, (c) => '〇一二三四五六七八九'[+c] || c)
    .replace(/[第季部]/g, '');
}

/**
 * zip0 的 API 在搜不到结果时会返回一份固定的"热门兜底列表"（与关键词无关），
 * 看起来就像搜什么都一样。这里做相关性过滤：标题与关键词互相不包含的结果
 * 一律丢弃；过滤后一条不剩就返回空数组，让聚合层如实显示"ZIP0 0 条"。
 */
function relevant(list, kw) {
  const k = normSeason(kw);
  if (!k) return [];
  return list.filter((it) => {
    const t = normSeason(it.title);
    if (!t) return false;
    return t.includes(k) || k.includes(t);
  });
}

/** 生成重查变体：去掉结尾的季数标记（"庆余年2"→"庆余年"、"斗罗大陆第二季"→"斗罗大陆"） */
function kwVariant(kw) {
  const v = String(kw || '')
    .replace(/(第[0-9〇一二三四五六七八九十百]+[季部]|[0-9]+|[〇一二三四五六七八九十百]+)$/, '')
    .trim();
  return normTitle(v).length >= 2 ? v : '';
}

function trimCache(map, max) {
  if (map.size <= max) return;
  const oldest = [...map.entries()].sort((a, b) => a[1].ts - b[1].ts).slice(0, map.size - max);
  for (const [k] of oldest) map.delete(k);
}

async function queryApi(kw) {
  const url =
    BASE + '/api/videos/search?query=' + encodeURIComponent(kw) + '&page=1&limit=40';
  const txt = await getText(url, {
    headers: { Referer: BASE + '/', Accept: 'application/json' },
    timeout: 15000,
    retry: 2,
    accept: 'application/json',
  });
  let d;
  try {
    d = JSON.parse(txt);
  } catch (e) {
    throw new Error('zip0 返回的不是 JSON');
  }
  if (!d || d.success !== true) throw new Error('zip0 接口返回异常');
  const out = [];
  for (const v of d.data || []) {
    let src = '';
    let vid = '';
    try {
      const u = new URL(v.url);
      src = (u.searchParams.get('source') || '').toLowerCase();
      vid = u.searchParams.get('id') || '';
    } catch (e) {
      /* url 字段缺失或非法，跳过 */
    }
    if (!src || !vid) continue;
    out.push({
      source: 'zip0',
      src,
      vid,
      title: v.title || '未命名',
      remarks: v.remarks || '',
      score: v.score || '',
      category: v.category || '',
      actors: v.actors || '',
      year: v.year || '',
      episodeCount: v.episodeCount || 0,
    });
  }
  return out;
}

/**
 * 把同一部剧的多个采集源合并成一条搜索结果：
 *  - key = 归一化标题 + 年份，同年同名才合并（不同年份的翻拍分开）
 *  - 同组里如果既有正片又有预告片，丢掉预告片，避免用预告片当默认线路
 *  - 主项取集数最多的那个源，保证默认线路尽量完整
 *  - 合并后的 id 用 ~ 串联所有候选源，详情里逐条展开成线路
 */
function mergeByTitle(list) {
  const groups = new Map();
  for (const it of list) {
    const key = normTitle(it.title) + '|' + (it.year || '');
    let g = groups.get(key);
    if (!g) {
      g = [];
      groups.set(key, g);
    }
    // 同一个采集源重复出现只保留一条
    if (!g.some((x) => x.src === it.src)) g.push(it);
  }

  const out = [];
  for (const g of groups.values()) {
    const noTrailer = g.filter((x) => !/预告/.test(x.remarks));
    const picked = (noTrailer.length ? noTrailer : g).slice();
    picked.sort((a, b) => (b.episodeCount || 0) - (a.episodeCount || 0));

    const main = picked[0];
    const id = picked.map((x) => x.src + ':' + x.vid).join('~');
    // 卡片角标位置很窄：多线路只标「N 条线路」，单线路保留原来的「源名 · 状态」
    const note =
      picked.length > 1
        ? picked.length + ' 条线路'
        : [main.src.toUpperCase(), main.remarks].filter(Boolean).join(' · ');

    out.push({
      source: 'zip0',
      id,
      title: main.title,
      pic: '', // 搜索 API 不带海报；进详情后有
      note,
      actors: main.actors,
      year: main.year,
      episodeCount: main.episodeCount,
    });
  }
  return out;
}

async function search(kw) {
  const list = await queryApi(kw);
  const hits = relevant(list, kw);
  if (hits.length) return mergeByTitle(hits);

  // 第一轮零命中：用去掉季数的变体词重查一次（网页搜索能匹配"庆余年2"→"第二季"，这里补齐）
  const variant = kwVariant(kw);
  if (variant && variant !== normTitle(kw)) {
    const list2 = await queryApi(variant);
    return mergeByTitle(relevant(list2, kw));
  }
  return [];
}

/** 拉取某条线路（采集源）的 watch 页，同一线路并发去重 + 30 分钟缓存 */
function loadWatch(src, vid) {
  const key = src + ':' + vid;
  const hit = watchCache.get(key);
  if (hit && Date.now() - hit.ts < WATCH_TTL) return Promise.resolve(hit.data);

  const running = watchInflight.get(key);
  if (running) return running;

  const url = BASE + '/watch?source=' + encodeURIComponent(src) + '&id=' + encodeURIComponent(vid) + '&episode=1';
  const p = getText(url, {
    headers: { Referer: BASE + '/', Accept: 'text/html' },
    timeout: 15000,
    retry: 1,
  })
    .then((html) => {
      const d = extractFromWatch(html);
      if (!d.episodes.length) throw new Error('这条线路没有解析到分集');
      watchCache.set(key, { ts: Date.now(), data: d });
      trimCache(watchCache, WATCH_CACHE_MAX);
      return d;
    })
    .finally(() => watchInflight.delete(key));

  watchInflight.set(key, p);
  return p;
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

/** 首个成功的线路：详情先拿最快的一条出来，不等慢源 */
function firstSuccess(promises) {
  return new Promise((resolve, reject) => {
    let left = promises.length;
    if (!left) return reject(new Error('没有可用的线路'));
    for (const p of promises) {
      p.then(
        (v) => {
          if (v) resolve(v);
          else if (--left === 0) reject(new Error('没有解析到分集，可能已下架'));
        },
        () => {
          if (--left === 0) reject(new Error('没有解析到分集，可能已下架'));
        }
      );
    }
  });
}

/**
 * 详情：并行拉所有采集源的 watch 页，但只等第一条成功的主线，
 * 其余线路最多再等 LINE_GRACE_MS，没赶上的先用主线集数占位。
 * 这样 8 条线路的剧也能在 2~4 秒内打开，而不是等最慢的那条。
 */
async function detail(id) {
  const key = String(id || '');
  const cached = detailCache.get(key);
  if (cached && Date.now() - cached.ts < DETAIL_CACHE_TTL) return cached.data;

  const cands = parseCandidates(key).slice(0, MAX_LINES);
  const pending = cands.map((c, i) =>
    loadWatch(c.src, c.vid).then(
      (d) => ({ pid: i, src: c.src, d }),
      () => null
    )
  );
  const got = new Map();
  pending.forEach((p, i) => {
    p.then((v) => {
      if (v) got.set(i, v);
    }, () => {});
  });

  const first = await firstSuccess(pending);
  await Promise.race([Promise.all(pending), sleep(LINE_GRACE_MS)]);

  const d = first.d;
  const meta = {};
  if (d.remarks) meta['状态'] = d.remarks;
  if (d.year) meta['年代'] = d.year;
  if (d.area) meta['地区'] = d.area;
  if (d.category) meta['类型'] = d.category;
  if (d.language) meta['语言'] = d.language;
  if (d.actors) meta['主演'] = d.actors;
  if (d.director) meta['导演'] = d.director;
  if (d.score && d.score !== '0.0') meta['评分'] = d.score;

  // 主线排第一（默认选中），其余按候选顺序；pid 始终是候选下标，
  // 这样 resolve(id, pid) 能直接找回对应的采集源。
  const order = [first.pid].concat(cands.map((_, i) => i).filter((i) => i !== first.pid));
  const groups = order.map((i) => {
    const v = got.get(i);
    const eps = v ? v.d.episodes : d.episodes;
    return {
      pid: i,
      name: 'ZIP0 · ' + cands[i].src.toUpperCase(),
      episodes: eps.map((e, k) => ({ epid: k, name: e.name })),
      // 还没拉到分集的线路先占位，点它时 resolve 会等这一次拉取完成
      pending: !v,
    };
  });

  const data = {
    source: 'zip0',
    id: key,
    title: d.title || '未命名',
    pic: d.poster,
    meta,
    groups,
    url:
      BASE +
      '/watch?source=' +
      encodeURIComponent(cands[first.pid].src) +
      '&id=' +
      encodeURIComponent(cands[first.pid].vid) +
      '&episode=1',
  };

  // 有线路还没拉完时不缓存，避免把占位集数固化 30 分钟
  if (!groups.some((g) => g.pending)) {
    detailCache.set(key, { ts: Date.now(), data });
    trimCache(detailCache, DETAIL_CACHE_MAX);
  }
  return data;
}

/** 按 pid（线路，即候选采集源下标）+ epid（集数）取真实播放地址 */
async function resolve(id, pid, epid) {
  const cands = parseCandidates(id);
  const idx = parseInt(pid, 10);
  const c = (Number.isInteger(idx) && cands[idx]) || cands[0];
  const d = await loadWatch(c.src, c.vid);
  const ep = d.episodes[parseInt(epid, 10) || 0];
  if (!ep) throw new Error('这条线路只有 ' + d.episodes.length + ' 集，请换一条线路');
  return { m3u8: ep.url, player: '' };
}

module.exports = {
  id: 'zip0',
  name: 'ZIP0',
  enabled: CFG.SRC_ZIP0_ENABLED,
  search,
  detail,
  resolve,
  _parseCandidates: parseCandidates,
};
