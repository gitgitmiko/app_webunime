package com.webunime.tv.data

/**
 * Bilibili.tv (Bstation) tidak punya player embed dan CDN-nya wajib Referer bilibili.tv,
 * jadi halaman /id/play|video dimuat langsung di WebView lalu semua elemen selain
 * player disembunyikan (header, popup "unduh aplikasi", komentar) dan player dibuat layar penuh.
 * SPA Bstation menghidrasi ulang <head>, jadi style dipasang lagi tiap kali hilang.
 */
object BstationPage {
    fun isBstation(url: String?): Boolean {
        val host = runCatching { java.net.URI(url.orEmpty()).host }.getOrNull()?.lowercase() ?: return false
        return host == "bilibili.tv" || host.endsWith(".bilibili.tv")
    }

    const val ONLY_PLAYER_JS: String = """
(function(){
  if (window.__wuBstation) return; window.__wuBstation = 1;
  var css = 'html,body{background:#000!important;overflow:hidden!important}' +
    'body *:not(.bstar-player):not(.bstar-player *){visibility:hidden!important}' +
    '.bstar-player{visibility:visible!important;position:fixed!important;left:0!important;top:0!important;' +
    'width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;' +
    'margin:0!important;z-index:2147483647!important;background:#000!important;transform:none!important}' +
    '.bstar-player video{object-fit:contain!important}';
  function add(){
    if (!document.documentElement || document.getElementById('wu-bstation')) return;
    var s = document.createElement('style'); s.id = 'wu-bstation'; s.textContent = css;
    (document.head || document.documentElement).appendChild(s);
  }
  add();
  new MutationObserver(add).observe(document, { childList: true, subtree: true });
})();
"""
}
