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

    /** "a.b.example.com" -> "example.com", "x.example.com.tw" -> "example.com.tw" */
    fun site(host: String): String {
        val parts = host.lowercase().split('.')
        if (parts.size <= 2 || parts.last().all(Char::isDigit)) return host.lowercase()
        return parts.takeLast(if (parts.last().length == 2 && parts[parts.size - 2].length <= 3) 3 else 2).joinToString(".")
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

/** Runs in every frame: hides the empty boxes ads leave behind and stops pop-up windows. */
object AdScript {
    private const val HIDE = "ins.adsbygoogle,[id^=\"google_ads_\"],[id^=\"div-gpt-ad\"],[id^=\"taboola-\"]," +
        ".OUTBRAIN,[id^=\"ScriptRoot\"],iframe[src*=\"doubleclick.net\"],iframe[src*=\"googlesyndication.com\"]," +
        "iframe[src*=\"exoclick.com\"],iframe[src*=\"exosrv.com\"],iframe[src*=\"magsrv.com\"]," +
        "iframe[src*=\"juicyads.com\"],iframe[src*=\"trafficjunky.net\"],iframe[src*=\"tsyndicate.com\"]," +
        "iframe[src*=\"adsterra.com\"],iframe[src*=\"popads.net\"]"

    fun build(blockPopups: Boolean, allowedSites: Set<String>) = """
(function () {
  if (window.__myVideoAds) return;
  Object.defineProperty(window, '__myVideoAds', { value: true });
  var bridge = window.${PageScript.BRIDGE};
  function site(h) {
    var p = h.toLowerCase().split('.');
    if (p.length <= 2 || /^\d+$/.test(p[p.length - 1])) return h.toLowerCase();
    return p.slice(p[p.length - 1].length === 2 && p[p.length - 2].length <= 3 ? -3 : -2).join('.');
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

  if (!$blockPopups) return;
  var signIn = /${PopupFilter.SIGN_IN}/;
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
