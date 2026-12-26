package com.jimmy.myvideo

import org.json.JSONArray
import java.io.InputStream
import java.nio.ByteBuffer

/** Decides which hosts belong to advertising. Everything is looked up on the phone. */
object AdFilter {
    // Whole networks; the list below often names only some of their hosts.
    private val networks = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "googletagservices.com", "adnxs.com", "exoclick.com", "exosrv.com",
        "popads.net", "popcash.net", "propellerads.com", "onclickads.net",
        "trafficjunky.net", "juicyads.com", "hilltopads.net", "adsterra.com",
        "adskeeper.com", "ad-maven.com", "galaksion.com", "magsrv.com", "tsyndicate.com",
        "onclckmn.com", "taboola.com", "outbrain.com", "mgid.com"
    )

    /** Sorted 64-bit hashes, see tools/update-ad-hosts.py. */
    @Volatile private var hashes = LongArray(0)

    fun load(input: InputStream) {
        val data = ByteBuffer.wrap(input.use { it.readBytes() }).asLongBuffer()
        hashes = LongArray(data.remaining()).also { data.get(it) }
    }

    private fun hash(text: String): Long {
        var value = -0x340d631b7bdddcdbL // FNV-1a
        for (c in text) value = (value xor c.code.toLong()) * 0x100000001b3L
        return value
    }

    fun blocks(host: String?): Boolean {
        var name = host?.lowercase()?.trimEnd('.') ?: return false
        val list = hashes
        while ('.' in name) {
            if (name in networks || list.binarySearch(hash(name)) >= 0) return true
            name = name.substringAfter('.')
        }
        return false
    }

    /**
     * What countries put before their two letters (com.tw, co.uk). Not told by length: in
     * www.abc.tv the short part is the name of the site itself.
     */
    const val SECOND_LEVEL = "ac|co|com|ed|edu|go|gob|gouv|gov|govt|gr|idv|lg|ltd|mil|ne|net|nhs|nom|or|org|plc|re|sch"
    private val secondLevel = SECOND_LEVEL.split('|').toSet()

    /** "a.b.example.com" -> "example.com", "x.example.com.tw" -> "example.com.tw" */
    fun site(host: String): String {
        val parts = host.lowercase().split('.')
        if (parts.size <= 2 || parts.last().all(Char::isDigit)) return host.lowercase()
        return parts.takeLast(if (parts.last().length == 2 && parts[parts.size - 2] in secondLevel) 3 else 2).joinToString(".")
    }

    /** True when [host] is one of the sites the user turned ad blocking off for. */
    fun allowed(host: String, allowedSites: Set<String>) = site(host) in allowedSites
}

/** Which new windows may come to the front by themselves; all others only when the user asks. */
object PopupFilter {
    // Sign-in windows have to keep working.
    const val SIGN_IN = """(^|\.)(accounts\.google\.com|appleid\.apple\.com|facebook\.com|access\.line\.me|login\.microsoftonline\.com|login\.live\.com|api\.twitter\.com|x\.com|discord\.com|github\.com)$"""
    private val signIn = Regex(SIGN_IN)
    private val search = Regex("""(^|\.)(google\.[a-z.]{2,6}|bing\.com|duckduckgo\.com|search\.yahoo\.com)$""")

    fun allows(opener: String, target: String): Boolean =
        AdFilter.site(opener) == AdFilter.site(target) || signIn.containsMatchIn(target) || search.containsMatchIn(opener)

    fun isSignIn(host: String) = signIn.containsMatchIn(host)
}

/** Runs in every frame: hides ads floating over the page and the empty boxes ads leave behind, and stops pop-up windows. */
object AdScript {
    private const val HIDE = "ins.adsbygoogle,[id^=\"google_ads_\"],[id^=\"div-gpt-ad\"],[id^=\"taboola-\"]," +
        ".OUTBRAIN,[id^=\"ScriptRoot\"],iframe[src*=\"doubleclick.net\"],iframe[src*=\"googlesyndication.com\"]," +
        "iframe[src*=\"exoclick.com\"],iframe[src*=\"exosrv.com\"],iframe[src*=\"magsrv.com\"]," +
        "iframe[src*=\"juicyads.com\"],iframe[src*=\"trafficjunky.net\"],iframe[src*=\"tsyndicate.com\"]," +
        "iframe[src*=\"adsterra.com\"],iframe[src*=\"popads.net\"]"

    /**
     * Boxes that stay over the page while it scrolls, or lie on top of a player. Only those that
     * look like advertising go: mostly a link to another site, a foreign frame that is no player,
     * or named as an ad. Menus, sign-in, captchas, cookie questions and videos have to stay.
     */
    private const val FLOATING = """
  function float() {
    var keepFrame = /captcha|challenges\.cloudflare|arkoselabs|geetest|consent|privacy|cookie|gdpr|stripe\.com|paypal|login|signin|oauth/i;
    var adName = /(^|[\s_-])(ads?|adv|advert\w*|sponsor\w*|popunder|interstitial|ad-?(box|banner|float|layer|pop|wrap)\w*|float(ing)?-?ad\w*)(?=[\s_\d-]|$)/i;
    function foreign(address) {
      var u;
      try { u = new URL(address, document.baseURI); } catch (e) { return false; }
      return /^https?:$/.test(u.protocol) && !signIn.test(u.hostname) &&
        site(u.hostname) !== site(location.hostname) && site(u.hostname) !== site(page);
    }
    function area(e) {
      var r = e.getBoundingClientRect(), w = Math.min(r.right, innerWidth) - Math.max(r.left, 0), h = Math.min(r.bottom, innerHeight) - Math.max(r.top, 0);
      return w > 0 && h > 0 ? w * h : 0;
    }
    function all(e, what) {
      var found = [].slice.call(e.querySelectorAll(what));
      if (e.matches && e.matches(what)) found.push(e);
      if (e.shadowRoot) found = found.concat([].slice.call(e.shadowRoot.querySelectorAll(what)));
      return found;
    }
    function isAd(e, whole) {
      // Some sites keep their whole page in such a box.
      if (e.querySelector('main,article') || (e.innerText || '').length > 400) return false;
      // Something to fill in, or a player: the page needs it.
      if (all(e, 'input:not([type=hidden]):not([type=button]):not([type=submit]),textarea,select,[type=password]').length) return false;
      if (all(e, 'video').some(function (v) { var a = v.closest('a[href]'); return !a || !foreign(a.href); })) return false;
      var frames = all(e, 'iframe').filter(function (f) { return area(f) > 1500; });
      if (frames.some(function (f) { return f.allowFullscreen || /fullscreen/.test(f.allow || '') || keepFrame.test(f.src + ' ' + f.id + ' ' + f.name + ' ' + f.title); })) return false;
      if (adName.test(e.id + ' ' + (e.getAttribute('class') || ''))) return true;
      if (frames.some(function (f) {
        if (f.src && !/^(about|javascript):/.test(f.src)) return foreign(f.src) && area(f) >= whole * .4;
        // Written by a script of this page: what is in it can be looked at.
        try { return f.contentDocument && f.contentDocument.body && area(f) >= whole * .4 &&
          [].some.call(f.contentDocument.querySelectorAll('a[href]'), function (a) { return foreign(a.href); }); } catch (x) { return false; }
      })) return true;
      return all(e, 'a[href]').some(function (a) {
        var pictures = all(a, 'img,picture,video,canvas,svg'), size = Math.max.apply(null, [area(a)].concat(pictures.map(area)));
        if (size < whole * .5) return false;
        if (foreign(a.href)) return true;
        // Counted on the way out: an own address, but a picture that opens a new window.
        return pictures.length > 0 && (a.target === '_blank' || /sponsored|nofollow/.test(a.rel)) && !all(e, 'nav,button[aria-expanded]').length;
      });
    }
    function covers(e) { return area(e) >= innerWidth * innerHeight * .8; }
    function remove(e) {
      var wide = covers(e);
      e.style.setProperty('display', 'none', 'important');
      [e.previousElementSibling, e.nextElementSibling].forEach(function (n) {
        // The dark sheet behind it.
        if (n && !n.children.length && !n.textContent.trim() && covers(n) && getComputedStyle(n).position === 'fixed') {
          n.style.setProperty('display', 'none', 'important');
          wide = true;
        }
      });
      if (wide) [document.documentElement, document.body].forEach(function (n) {
        if (getComputedStyle(n).overflowY === 'hidden') n.style.setProperty('overflow', 'auto', 'important');
      });
      try { bridge.postMessage(JSON.stringify({ t: 'floating', what: (e.tagName + ' ' + e.id + ' ' + (e.getAttribute('class') || '')).slice(0, 80) })); } catch (x) {}
    }
    function look() {
      if (document.hidden || !document.body || innerWidth < 100 || innerHeight < 100) return;
      var xs = [], ys = [], i;
      for (i = 0; i < 7; i++) xs.push(12 + (innerWidth - 24) * i / 6);
      for (i = 0; i < 13; i++) ys.push(12 + (innerHeight - 24) * i / 12);
      // What lies under a removed box may be the next one.
      for (var round = 0; round < 4; round++) {
        var seen = new Set(), hit = null;
        for (var x = 0; x < xs.length && !hit; x++) for (var y = 0; y < ys.length && !hit; y++) {
          var chain = [];
          for (var e = document.elementFromPoint(xs[x], ys[y]); e && e !== document.body && e !== document.documentElement; e = e.parentElement) {
            if (seen.has(e)) break;
            seen.add(e);
            chain.push(e);
          }
          for (i = chain.length - 1; i >= 0 && !hit; i--) {
            var c = getComputedStyle(chain[i]), whole = area(chain[i]);
            if (whole < 1500) continue;
            if (c.position === 'fixed' || c.position === 'sticky' || (c.position === 'absolute' && +c.zIndex >= 100))
              if (isAd(chain[i], whole)) hit = chain[i];
          }
        }
        if (!hit) return;
        remove(hit);
      }
    }
    var due = 0;
    function soon() { if (!due) due = setTimeout(function () { due = 0; try { look(); } catch (e) {} }, 300); }
    new MutationObserver(soon).observe(document, { childList: true, subtree: true, attributes: true, attributeFilter: ['style', 'class', 'src', 'href'] });
    addEventListener('load', soon);
    addEventListener('scroll', soon, { passive: true, capture: true });
    // Pictures and frames get their size later, without any change to the page.
    setInterval(soon, 2000);
  }
"""

    fun build(blockPopups: Boolean, blockFloating: Boolean, allowedSites: Set<String>) = """
(function () {
  if (window.__myVideoAds) return;
  Object.defineProperty(window, '__myVideoAds', { value: true });
  var bridge = window.${PageScript.BRIDGE};
  function site(h) {
    var p = h.toLowerCase().split('.');
    if (p.length <= 2 || /^\d+$/.test(p[p.length - 1])) return h.toLowerCase();
    return p.slice(p[p.length - 1].length === 2 && /^(${AdFilter.SECOND_LEVEL})$/.test(p[p.length - 2]) ? -3 : -2).join('.');
  }
  // The page in the address bar decides, also for the frames inside it.
  var above = location.ancestorOrigins, page = location.hostname;
  try { if (above && above.length) page = new URL(above[above.length - 1]).hostname; } catch (e) {}
  if (${JSONArray(allowedSites.sorted())}.indexOf(site(page)) >= 0) return;

  function hide() {
    if (!document.documentElement) return false;
    var s = document.createElement('style');
    s.textContent = '$HIDE{display:none!important}';
    document.documentElement.appendChild(s);
    return true;
  }
  if (!hide()) document.addEventListener('readystatechange', hide, { once: true });

  var signIn = /${PopupFilter.SIGN_IN}/;
$FLOATING
  if ($blockFloating) float();

  if (!$blockPopups) return;
  function stop(address) {
    var u;
    try { u = new URL(address, document.baseURI); } catch (e) { return false; }
    if (!/^https?:$/.test(u.protocol) || signIn.test(u.hostname)) return false;
    if (site(u.hostname) === site(location.hostname) || site(u.hostname) === site(page)) return false;
    // Without a tap the page did it by itself: not worth a message.
    var tapped = !navigator.userActivation || navigator.userActivation.isActive;
    try { if (tapped) bridge.postMessage(JSON.stringify({ t: 'popup', url: u.href })); } catch (e) {}
    return true;
  }
  function here(target) { return /^_(self|top|parent)$/i.test(target || ''); }
  var realOpen = window.open;
  window.open = function (address, target) {
    if (address && !here(target) && stop(address)) return null;
    return realOpen.apply(this, arguments);
  };
  function opens(a) { return a && a.href && a.target && !here(a.target); }
  var realClick = HTMLElement.prototype.click;
  HTMLElement.prototype.click = function () {
    if (this instanceof HTMLAnchorElement && opens(this) && stop(this.href)) return;
    return realClick.apply(this, arguments);
  };
  // Links the user taps are left alone; clicks made up by a script are not.
  window.addEventListener('click', function (e) {
    if (e.isTrusted || !e.target || !e.target.closest) return;
    var a = e.target.closest('a[target]');
    if (opens(a) && stop(a.href)) { e.preventDefault(); e.stopImmediatePropagation(); }
  }, true);
})();
""".trimIndent()
}
