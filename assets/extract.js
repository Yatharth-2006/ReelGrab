// Optimized Instagram extractor for hidden WebView fallback (ReelGrab v3.0).
(async function (code) {
  var info = 'page ' + location.pathname;
  try {
    const find = (o) => {
      if (!o || typeof o !== 'object') return null;
      const m = o.xig_polaris_media;
      if (m && m.if_not_gated_logged_out) return m.if_not_gated_logged_out;
      if (o.xdt_shortcode_media) return o.xdt_shortcode_media;
      if (o.shortcode_media && (o.shortcode_media.video_url || o.shortcode_media.edge_sidecar_to_children || o.shortcode_media.display_url)) {
        return o.shortcode_media;
      }
      for (const k in o) {
        if (!Object.prototype.hasOwnProperty.call(o, k)) continue;
        const r = find(o[k]);
        if (r) return r;
      }
      return null;
    };

    let item = null;
    const scripts = document.querySelectorAll('script[type="application/json"]');
    for (const s of scripts) {
      const txt = s.textContent || '';
      if (!txt.includes('xig_polaris_media') && !txt.includes('xdt_shortcode_media') && !txt.includes('video_versions')) continue;
      try { item = find(JSON.parse(txt)); } catch (e) {}
      if (item) break;
    }

    if (!item) {
      let lsd = (document.documentElement.innerHTML.match(/\["LSD",\[\],\{"token":"([^"]+)"/) || [])[1];
      const eqmc = document.getElementById('__eqmc');
      if (!lsd && eqmc) {
        try { lsd = JSON.parse(eqmc.textContent).l; } catch (e) {}
      }
      const abc = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
      let id = BigInt(0);
      const raw = code.length > 28 ? code.slice(0, -28) : code;
      for (const c of raw) {
        const idx = abc.indexOf(c);
        if (idx >= 0) id = id * BigInt(64) + BigInt(idx);
      }
      const base = { 'X-IG-App-ID': '936619743392459', 'X-ASBD-ID': '198387', 'X-IG-WWW-Claim': '0' };
      const csrf = (document.cookie.match(/csrftoken=([^;]+)/) || [])[1] || '';

      // Primary RelayModern GraphQL query
      const name = 'PolarisLoggedOutDesktopWWWPostRootContentQuery';
      const res = await fetch('/api/graphql', {
        method: 'POST',
        credentials: 'include',
        headers: Object.assign({
          'Content-Type': 'application/x-www-form-urlencoded',
          'X-FB-Friendly-Name': name,
          'X-FB-LSD': lsd || '',
          'X-CSRFToken': csrf,
          'X-Requested-With': 'XMLHttpRequest'
        }, base),
        body: new URLSearchParams({
          lsd: lsd || '',
          fb_api_caller_class: 'RelayModern',
          fb_api_req_friendly_name: name,
          server_timestamps: 'true',
          variables: JSON.stringify({ media_id: String(id) }),
          doc_id: '27130156389949648'
        })
      });
      info += ', q ' + res.status;
      if (res.status === 429) {
        return ReelGrab.done('', 'Instagram is rate-limiting requests. Please wait a few minutes.');
      }
      const text = (await res.text()).replace(/^for \(;;\);/, '');
      try {
        const json = JSON.parse(text);
        item = ((json.data || {}).xig_polaris_media || {}).if_not_gated_logged_out
          || (json.data || {}).xdt_shortcode_media;
      } catch (e) {}
    }

    // Last-resort DOM video fallback
    if (!item) {
      const vid = document.querySelector('video');
      const src = vid && (vid.currentSrc || vid.src || (vid.querySelector('source') && vid.querySelector('source').src));
      if (src && src.startsWith('https://')) {
        const poster = vid.poster || (document.querySelector('meta[property="og:image"]') || {}).content || '';
        const title = (document.querySelector('meta[property="og:title"]') || {}).content || '';
        item = {
          user: { username: (title.match(/@([\w.]+)/) || [])[1] || 'instagram' },
          caption: { text: (document.querySelector('meta[property="og:description"]') || {}).content || '' },
          image_versions2: poster ? { candidates: [{ url: poster }] } : {},
          video_versions: [{ width: vid.videoWidth || 1080, height: vid.videoHeight || 1920, url: src }]
        };
      }
    }

    if (!item) {
      return ReelGrab.done('', 'This post may be private or requires an Instagram login. (' + info + ')');
    }
    ReelGrab.done(JSON.stringify(item), '');
  } catch (e) {
    ReelGrab.done('', 'Could not read Instagram response. (' + info + ', ' + e.name + ')');
  }
})
