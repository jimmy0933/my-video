package com.jimmy.myvideo

import org.json.JSONObject

/** A video on the page; position in CSS pixels of the visible area. */
data class PageVideo(
    val id: String,
    val url: String,
    val left: Float, val top: Float, val width: Float, val height: Float,
    val seconds: Double,
    val playing: Boolean,
    val frameUrl: String,
    val frameTitle: String,
    /** False while it has not been played yet; its address may then still be unknown. */
    val started: Boolean = true
)

data class PageVideos(
    val viewportWidth: Float, val videos: List<PageVideo>,
    /** Something that looks like a player is there, although no video element is yet. */
    val player: Boolean = false
)

/**
 * Runs in every frame before the site's own scripts. It watches which videos there are and
 * where, and which playlists / files the page names or its player loaded. Embedded players
 * (iframes) pass their videos up to the page around them, which adds its own offset.
 * Only when asked (download tapped on a video that was never played) it starts a player,
 * silently, so that the site loads the address; END stops it again.
 */
object PageScript {
    const val BRIDGE = "myVideoBridge"

    val WATCH = """
(function () {
  if (window.__myVideo) return;
  Object.defineProperty(window, '__myVideo', { value: {} });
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

  // Addresses written in the page's own scripts are known before anything is played.
  function scan() {
    try {
      var found = {}, left = 3e6;
      document.querySelectorAll('script:not([src])').forEach(function (e) {
        var s = e.textContent || '';
        if ((left -= s.length) < 0 || !/\.(m3u8|mpd|mp4)/i.test(s)) return;
        s = s.replace(/\\u002f/gi, '/').replace(/\\u0026/gi, '&').replace(/\\\//g, '/').replace(/&amp;/g, '&');
        (s.match(/["'`](?:https?:)?\/[^\s"'`<>\\]+?\.(?:m3u8|mpd|mp4)(?:\?[^\s"'`<>\\]*)?(?=["'`])/gi) || [])
          .forEach(function (u) { found[u.slice(1)] = 1; });
      });
      var urls = Object.keys(found);
      // A long list is an overview with previews, not the video of this page.
      if (urls.length <= 12) urls.forEach(function (u) {
        media(u, /\.m3u8/i.test(u) ? 'hls' : /\.mpd/i.test(u) ? 'dash' : 'file');
      });
    } catch (e) {}
  }
  document.addEventListener('DOMContentLoaded', scan);
  window.addEventListener('load', function () { setTimeout(scan, 1200); });
  if (document.readyState !== 'loading') scan();

  // Every video on the page; started ones also inside closed shadow roots.
  var videos = new Set(), nextId = 1, ids = new WeakMap();
  var quiet = false, begun = new Map();
  function hush(v) {
    if (!quiet || begun.has(v)) return;
    begun.set(v, v.muted);
    v.muted = true;
  }
  function add(v) { if (v && v.tagName === 'VIDEO') { videos.add(v); if (!v.paused) hush(v); } }
  try {
    var realPlay = HTMLMediaElement.prototype.play;
    HTMLMediaElement.prototype.play = function () { add(this); if (this.tagName === 'VIDEO') hush(this); return realPlay.apply(this, arguments); };
  } catch (e) {}
  ['play', 'playing', 'timeupdate'].forEach(function (n) {
    document.addEventListener(n, function (e) { add(e.target); }, true);
  });

  var children = new Map();
  window.addEventListener('message', function (e) {
    var d = e.data;
    if (d && e.source === window.parent && typeof d.__myVideoBegin === 'string') {
      e.stopImmediatePropagation(); begin(d.__myVideoBegin); return;
    }
    if (d && e.source === window.parent && d.__myVideoEnd) { e.stopImmediatePropagation(); end(); return; }
    if (!d || !Array.isArray(d.__myVideoList)) return;
    e.stopImmediatePropagation();
    children.set(e.source, { at: Date.now(), list: d.__myVideoList.slice(0, 20) });
  }, true);

  function box(e) { var r = e.getBoundingClientRect(); return r.width >= 200 && r.height >= 112 ? r.width * r.height : 0; }
  function biggest(list) {
    var best = null, size = 0;
    list.forEach(function (e) { var n = box(e); if (n > size) { best = e; size = n; } });
    return best;
  }
  var PLAY = '.vjs-big-play-button,.jw-icon-display,.jw-display-icon-display,.plyr__control--overlaid,.mejs__overlay-button,' +
    '.fp-play,.art-state,.dplayer-play-icon,.xgplayer-start,[class*="big-play"],[class*="bigplay"],[id*="play-button"],[class*="play-overlay"]';
  function playButton() {
    var all = document.querySelectorAll(PLAY);
    for (var i = 0; i < all.length; i++) {
      var r = all[i].getBoundingClientRect();
      if (r.width >= 24 && r.height >= 24) return all[i];
    }
    return null;
  }
  function players() {
    return Array.prototype.filter.call(document.querySelectorAll('iframe'), function (f) {
      return (f.allowFullscreen || /fullscreen/.test(f.getAttribute('allow') || '')) && box(f) > 0;
    });
  }
  function press(e) { try { e.click(); } catch (x) {} }
  function start(v) {
    if (!v.paused) return;
    try { var p = v.play(); if (p) p.catch(function () {}); } catch (e) {}
    // Nothing to play yet: this site sets the video up when its own play button is pressed.
    setTimeout(function () {
      if (!quiet || v.readyState > 0) return;
      var b = playButton(), r = v.getBoundingClientRect();
      b = b || document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
      if (b) press(b);
    }, 700);
  }
  /** id: a video of this page or of a frame in it; '' = the main player, wherever it is. */
  function begin(id) {
    quiet = true;
    var inFrame = /^f(\d+)-(.*)$/.exec(id);
    if (inFrame) {
      var f = document.querySelectorAll('iframe')[+inFrame[1]];
      if (f) f.contentWindow.postMessage({ __myVideoBegin: inFrame[2] }, '*');
      return;
    }
    var all = Array.from(new Set(Array.from(videos).concat(Array.from(document.querySelectorAll('video')))));
    var v = id ? all.find(function (x) { return ids.get(x) === id; }) : biggest(all);
    if (v) return start(v);
    var b = playButton();
    if (b) return press(b);
    var frame = biggest(players());
    if (frame) frame.contentWindow.postMessage({ __myVideoBegin: '' }, '*');
  }
  function end() {
    quiet = false;
    begun.forEach(function (muted, v) { try { v.pause(); v.muted = muted; } catch (e) {} });
    begun.clear();
    document.querySelectorAll('iframe').forEach(function (f) {
      try { f.contentWindow.postMessage({ __myVideoEnd: 1 }, '*'); } catch (e) {}
    });
  }
  if (top) { window.__myVideo.begin = begin; window.__myVideo.end = end; }

  function own() {
    var list = [];
    document.querySelectorAll('video').forEach(function (v) { videos.add(v); });
    videos.forEach(function (v) {
      if (!v.isConnected) { if (v.paused) videos.delete(v); return; }
      var started = !v.paused || v.currentTime > 0;
      var r = v.getBoundingClientRect();
      if (r.width < 100 || r.height < 56) return;
      if (!started && (r.width < 200 || r.height < 112)) return;
      if (!ids.has(v)) ids.set(v, String(nextId++));
      var src = v.currentSrc || v.src || '';
      list.push({
        id: ids.get(v), url: /^https?:/.test(src) ? src : '',
        l: r.left, t: r.top, w: r.width, h: r.height,
        d: isFinite(v.duration) ? v.duration : 0, p: !v.paused, s: started,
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
      var text = JSON.stringify({ t: 'videos', width: w, list: list, player: !list.length && !!(players().length || playButton()) });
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

    /** Which page this is, where it is scrolled to, and how far it could be. */
    const val PLACE = "JSON.stringify({url:location.href,title:document.title,top:Math.round(scrollY),all:Math.round(document.documentElement.scrollHeight-innerHeight)})"

    /**
     * Back to a bookmarked place, from the moment there is something to see. Pages get longer while
     * they load, so it is tried until some seconds after that, but never against the user.
     */
    fun returnTo(top: Int) = """
(function () {
  var tries = 0, late = 0, there = 0, stop = false;
  ['touchstart', 'wheel', 'keydown'].forEach(function (n) {
    addEventListener(n, function () { stop = true; }, { capture: true, once: true, passive: true });
  });
  (function go() {
    var loaded = document.readyState === 'complete';
    if (stop || (loaded && (there > 3 || late++ > 40)) || tries++ > 240) return;
    if (Math.abs(scrollY - $top) < 3) there++;
    else { there = 0; scrollTo({ top: $top, behavior: 'instant' }); }
    setTimeout(go, 250);
  })();
})()
""".trimIndent()

    fun begin(id: String) = "window.__myVideo&&__myVideo.begin&&__myVideo.begin(" + JSONObject.quote(id) + ")"
    const val END = "window.__myVideo&&__myVideo.end&&__myVideo.end()"

    /** Far beyond any screen, and small enough to calculate with. */
    private const val FAR = 1_000_000.0

    /** As many as the script itself reports; each one gets a button. */
    private const val MAX_VIDEOS = 12

    /** Any page or frame can send this, so impossible numbers must not get to the screen. */
    fun decodeVideos(json: JSONObject): PageVideos {
        val list = json.optJSONArray("list")
        return PageVideos(
            json.optDouble("width", 0.0).takeIf { it in 1.0..FAR }?.toFloat() ?: 0f,
            (0 until minOf(list?.length() ?: 0, MAX_VIDEOS)).mapNotNull { i ->
                val v = list!!.optJSONObject(i) ?: return@mapNotNull null
                fun number(name: String) = v.optDouble(name, 0.0).takeIf { it.isFinite() } ?: 0.0
                fun place(name: String) = number(name).coerceIn(-FAR, FAR).toFloat()
                fun size(name: String) = number(name).coerceIn(0.0, FAR).toFloat()
                PageVideo(
                    v.optString("id"), v.optString("url").takeIf(BrowserAddress::isWebUrl).orEmpty(),
                    place("l"), place("t"), size("w"), size("h"),
                    number("d"), v.optBoolean("p"), v.optString("frame"), v.optString("title").take(300),
                    v.optBoolean("s", true)
                )
            }.distinctBy { it.id },
            json.optBoolean("player")
        )
    }
}
