/* ---------- Release facts: the one place to edit when a version ships ----------
   Both index.html and zh.html load this file, so a release changes one object instead of two.
   Every [data-r] / [data-apk] / [data-release] element on the page is filled from it.

   Still edited by hand on release (crawlers and no-JS visitors do not run this file):
   - the literal version labels in both HTML files
   - softwareVersion / fileSize / downloadUrl in each page's JSON-LD
   The HTML keeps /releases/latest as the no-JS fallback; with JS, [data-apk] points straight at
   this version's APK so a tap downloads the file instead of opening the release page. */
var RELEASE = {
  version: '0.5.52',
  versionCode: '104',
  size: '12 MB',
  sha256: '57a9bf1cea6147bd153c518395de86ef5110e6b3ba294e6aea0ef47fecaef370',
  githubReleaseUrl: 'https://github.com/Shmily0826/Appause/releases/latest'
};

(function () {
  var v = 'v' + RELEASE.version;
  var apk = 'https://github.com/Shmily0826/Appause/releases/download/' + v + '/Appause-' + v + '.apk';
  var rel = RELEASE.githubReleaseUrl;
  var map = {
    version: v,
    code: RELEASE.versionCode,
    size: (document.documentElement.lang === 'zh-CN' ? '约 ' : 'about ') + RELEASE.size,
    sha256: RELEASE.sha256,
    file: 'Appause-' + v + '.apk'
  };
  Object.keys(map).forEach(function (k) {
    document.querySelectorAll('[data-r="' + k + '"]').forEach(function (el) { el.textContent = map[k]; });
  });
  document.querySelectorAll('[data-apk]').forEach(function (el) { el.setAttribute('href', apk); });
  document.querySelectorAll('[data-release]').forEach(function (el) { el.setAttribute('href', rel); });
})();
