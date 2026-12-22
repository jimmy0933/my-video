package com.jimmy.myvideo

import org.json.JSONObject

/** A video that has been started on the page; position in CSS pixels of the visible area. */
data class PageVideo(
    val id: String,
    val url: String,
    val left: Float, val top: Float, val width: Float, val height: Float,
    val seconds: Double,
    val playing: Boolean,
    val frameUrl: String,
    val frameTitle: String
)

data class PageVideos(val viewportWidth: Float, val videos: List<PageVideo>)

/**
 * Runs in every frame before the site's own scripts. It only watches: which videos were
 * started and where they are, and which playlists / files the page's player loaded. Embedded
 * players (iframes) pass their videos up to the page around them, which adds its own offset.
 */
object PageScript {
    const val BRIDGE = "myVideoBridge"

    val WATCH = """
(function () {
  if (window.__myVideo) return;
  Object.defineProperty(window, '__myVideo', { value: true });
  var bridge = window.$BRIDGE;
  var top = window.parent === window;
  function send(o) { try { bridge.postMessage(JSON.stringify(o)); } catch (e) {} }

  var seen = {};
  function kindOfMime(m) {
    m = (m || '').toLowerCase();
    if (m.indexOf('mpegurl') >= 0) return 'hls';
    if (m.indexOf('dash+xml') >= 0) return 'dash';
    if (/^video\/(mp4|webm|quicktime|x-m4v)/.test(m)) return 'file';
    return '';
  }
  function media(url, kind) {
    try { url = new URL(url, document.baseURI).href; } catch (e) { return; }
    if (!/^https?:/.test(url) || seen[url]) return;
    seen[url] = 1;
    send({ t: 'media', url: url, kind: kind, frame: location.href });
  }
  function isText(m) { return !m || /text\/plain|octet-stream/i.test(m); }

  try {
    var realFetch = window.fetch;
    if (realFetch) window.fetch = function () {
      var result = realFetch.apply(this, arguments);
      result.then(function (r) {
        try {
          var m = r.headers.get('content-type') || '', k = kindOfMime(m);
          // Pieces of a stream are also video/mp4; only playlists are taken from here.
          if (k === 'hls' || k === 'dash') media(r.url, k);
          else if (isText(m) && Number(r.headers.get('content-length') || 1e9) < 2e6)
            r.clone().text().then(function (s) { if (/^\s*#EXTM3U/.test(s)) media(r.url, 'hls'); }, function () {});
        } catch (e) {}
      }, function () {});
      return result;
    };
  } catch (e) {}
  try {
    var realSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.send = function () {
      try {
        this.addEventListener('load', function () {
          try {
            var k = kindOfMime(this.getResponseHeader('content-type'));
            if (k !== 'hls' && k !== 'dash') {
              k = '';
              if ((this.responseType === '' || this.responseType === 'text') &&
                  /^\s*#EXTM3U/.test(this.responseText.slice(0, 64))) k = 'hls';
            }
            if (k) media(this.responseURL, k);
          } catch (e) {}
        });
      } catch (e) {}
      return realSend.apply(this, arguments);
    };
  } catch (e) {}

  // Every video that was ever started, also inside closed shadow roots.
  var videos = new Set(), nextId = 1, ids = new WeakMap();
  function add(v) { if (v && v.tagName === 'VIDEO') videos.add(v); }
  try {
    var realPlay = HTMLMediaElement.prototype.play;
    HTMLMediaElement.prototype.play = function () { add(this); return realPlay.apply(this, arguments); };
  } catch (e) {}
  ['play', 'playing', 'timeupdate'].forEach(function (n) {
    document.addEventListener(n, function (e) { add(e.target); }, true);
  });

  var children = new Map();
  window.addEventListener('message', function (e) {
    var d = e.data;
    if (!d || !Array.isArray(d.__myVideoList)) return;
    e.stopImmediatePropagation();
    children.set(e.source, { at: Date.now(), list: d.__myVideoList.slice(0, 20) });
  }, true);

  function own() {
    var list = [];
    videos.forEach(function (v) {
      if (!v.isConnected) { if (v.paused) videos.delete(v); return; }
      var r = v.getBoundingClientRect();
      if (r.width < 100 || r.height < 56) return;
      if (v.paused && !(v.currentTime > 0)) return;
      if (!ids.has(v)) ids.set(v, String(nextId++));
      var src = v.currentSrc || v.src || '';
      list.push({
        id: ids.get(v), url: /^https?:/.test(src) ? src : '',
        l: r.left, t: r.top, w: r.width, h: r.height,
        d: isFinite(v.duration) ? v.duration : 0, p: !v.paused,
        frame: location.href, title: document.title
      });
    });
    return list;
  }
  function embedded() {
    var list = [];
    if (!children.size) return list;
    var frames = document.querySelectorAll('iframe');
    for (var i = 0; i < frames.length; i++) {
      var f = frames[i], c = children.get(f.contentWindow);
      if (!c || Date.now() - c.at > 3000) continue;
      var r = f.getBoundingClientRect();
      if (r.width < 100 || r.height < 56) continue;
      var sx = f.offsetWidth ? r.width / f.offsetWidth : 1, sy = f.offsetHeight ? r.height / f.offsetHeight : 1;
      c.list.forEach(function (v) {
        // The part of the video that shows through the frame.
        var l = Math.max(0, +v.l || 0), t = Math.max(0, +v.t || 0);
        var right = Math.min(f.clientWidth, (+v.l || 0) + (+v.w || 0)), bottom = Math.min(f.clientHeight, (+v.t || 0) + (+v.h || 0));
        if (right - l < 60 || bottom - t < 40) return;
        list.push(Object.assign({}, v, {
          id: 'f' + i + '-' + v.id,
          l: r.left + (f.clientLeft + l) * sx, t: r.top + (f.clientTop + t) * sy,
          w: (right - l) * sx, h: (bottom - t) * sy
        }));
      });
    }
    return list;
  }
  var last = '';
  function tick() {
    try {
      var list = own().concat(embedded());
      if (!top) {
        if (list.length || last) window.parent.postMessage({ __myVideoList: list }, '*');
        last = list.length ? 'x' : '';
        return;
      }
      var vv = window.visualViewport;
      var w = vv ? vv.width : innerWidth, h = vv ? vv.height : innerHeight;
      var ox = vv ? vv.offsetLeft : 0, oy = vv ? vv.offsetTop : 0;
      list = list.map(function (v) { return Object.assign({}, v, { l: v.l - ox, t: v.t - oy }); })
        .filter(function (v) { return v.l < w && v.l + v.w > 0 && v.t < h && v.t + v.h > 0; }).slice(0, 12);
      var text = JSON.stringify({ t: 'videos', width: w, list: list });
      if (text !== last) { last = text; bridge.postMessage(text); }
    } catch (e) {}
  }
  setInterval(tick, 350);
  if (top) window.addEventListener('scroll', function () { requestAnimationFrame(tick); }, { passive: true, capture: true });
})();
""".trimIndent()

    /** Asked for when the user taps download: titles, and video files the page itself names. */
    val DETAILS = """
(function () {
  var urls = [], titles = [document.title];
  function add(u) { try { u = new URL(u, document.baseURI).href; if (/^https?:/.test(u)) urls.push(u); } catch (e) {} }
  document.querySelectorAll('meta[property="og:title"],meta[name="twitter:title"]').forEach(function (m) { titles.push(m.content); });
  var h = document.querySelector('h1'); if (h) titles.push(h.innerText);
  document.querySelectorAll('meta[property^="og:video"],meta[itemprop="contentURL"],meta[itemprop="contentUrl"]')
    .forEach(function (m) { if (/^https?:/.test(m.content || '')) add(m.content); });
  document.querySelectorAll('video[src],video source[src]').forEach(function (s) { add(s.getAttribute('src')); });
  document.querySelectorAll('script[type="application/ld+json"]').forEach(function (s) {
    (s.textContent.match(/"contentUrl"\s*:\s*"(?:[^"\\]|\\.)*"/gi) || []).forEach(function (m) {
      try { add(JSON.parse('{' + m + '}')[m.split('"')[1]]); } catch (e) {}
    });
  });
  return JSON.stringify({ titles: titles.slice(0, 5), urls: urls.slice(0, 20) });
})()
""".trimIndent()

    fun decodeVideos(json: JSONObject): PageVideos {
        val list = json.optJSONArray("list")
        return PageVideos(
            json.optDouble("width", 0.0).toFloat(),
            (0 until (list?.length() ?: 0)).mapNotNull { i ->
                val v = list!!.optJSONObject(i) ?: return@mapNotNull null
                fun number(name: String) = v.optDouble(name, 0.0).takeIf { it.isFinite() } ?: 0.0
                PageVideo(
                    v.optString("id"), v.optString("url").takeIf(BrowserAddress::isWebUrl).orEmpty(),
                    number("l").toFloat(), number("t").toFloat(), number("w").toFloat(), number("h").toFloat(),
                    number("d"), v.optBoolean("p"), v.optString("frame"), v.optString("title").take(300)
                )
            }.distinctBy { it.id }
        )
    }
}
