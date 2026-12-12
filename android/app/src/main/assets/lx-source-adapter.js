function activateLxSource(coda, sourceText, scriptInfo) {
  const events = Object.freeze({ inited: 'inited', request: 'request', updateAlert: 'updateAlert' });
  let onRequest;
  let sources;
  let initialized;
  const pending = new Promise(resolve => { initialized = resolve; });
  const buffer = {
    from(value, encoding = 'utf8') {
      if (value instanceof ArrayBuffer) return new Uint8Array(value);
      if (typeof value !== 'string') return Uint8Array.from(value);
      if (encoding === 'base64') return coda.codec.base64.decode(value);
      if (encoding === 'hex') return coda.codec.hex.decode(value);
      return encoding === 'latin1' || encoding === 'binary'
        ? coda.codec.latin1.encode(value) : coda.codec.utf8.encode(value);
    },
    bufToString(bytes, encoding = 'utf8') {
      if (encoding === 'hex') return coda.codec.hex.encode(bytes);
      if (encoding === 'base64') return coda.codec.base64.encode(bytes);
      return encoding === 'latin1' || encoding === 'binary'
        ? coda.codec.latin1.decode(bytes) : coda.codec.utf8.decode(bytes);
    }
  };
  const lx = Object.freeze({
    EVENT_NAMES: events,
    version: '2.0.0',
    env: 'mobile',
    currentScriptInfo: Object.freeze(scriptInfo),
    on(event, handler) {
      if (event === events.request && typeof handler === 'function') onRequest = handler;
    },
    send(event, value) {
      if (event === events.inited && !sources) {
        sources = value?.sources || {};
        initialized();
      }
    },
    request(url, options, callback) {
      if (typeof options === 'function') { callback = options; options = {}; }
      let cancelled = false;
      const init = { ...(options || {}) };
      const task = async () => {
        if (cancelled) return;
        if (init.formData && typeof init.formData === 'object') {
          init.body = coda.net.multipart(Object.entries(init.formData).map(([name, value]) => ({ name, value })));
        } else if (init.body && typeof init.body === 'object' && !ArrayBuffer.isView(init.body) && !(init.body instanceof ArrayBuffer)) {
          init.json = init.body;
          delete init.body;
        }
        const response = await coda.net.fetch(url, init);
        const text = await response.text();
        let body = text;
        try { body = JSON.parse(text); } catch (_) {}
        if (!cancelled) return { response, body };
      };
      Promise.resolve().then(task).then(result => {
        if (result && !cancelled) callback(null, {
          statusCode: result.response.status, statusMessage: result.response.statusText,
          headers: result.response.headers.toJSON(), body: result.body
        }, result.body);
      }, error => { if (!cancelled) callback(error, null, null); });
      return () => { cancelled = true; };
    },
    utils: Object.freeze({
      buffer,
      crypto: {
        aesEncrypt(data, mode, key, iv) {
          const parts = String(mode).toLowerCase().split('-');
          return coda.crypto.aes.encrypt(data, key, { mode: parts[parts.length - 1], iv });
        },
        md5: coda.crypto.md5,
        randomBytes: coda.crypto.randomBytes,
        rsaEncrypt(data, key) { return coda.crypto.rsa.encrypt(data, key); }
      },
      zlib: {
        async inflate(data) { return coda.codec.zlib.inflate(data, 'auto'); },
        async deflate(data) { return coda.codec.zlib.deflate(data); }
      }
    })
  });
  globalThis.lx = lx;
  globalThis.window = globalThis;
  (0, eval)(sourceText);
  return pending.then(() => {
    if (!onRequest) throw new Error('洛雪脚本未注册 request 事件');
    function music(song, action) {
      const source = song.lxSource;
      const spec = sources[source];
      if (!spec?.actions?.includes(action)) throw new Error('洛雪脚本未声明该平台或能力');
      const artists = Array.isArray(song.artists)
        ? song.artists.map(item => typeof item === 'string' ? item : item.name).join(' / ') : song.artists;
      const musicInfo = {
        id: song.id, songmid: song.id, name: song.title, singer: artists,
        albumName: typeof song.album === 'string' ? song.album : song.album?.name,
        source, img: song.coverUrl, ...(song.data || {}), ...(song.data?.lxMusicInfo || {})
      };
      return { source, spec, musicInfo };
    }
    coda.sources.register({
      id: coda.plugin.id,
      capabilities: {
        'playback.audio@1': {
          foreignSongs: true,
          async getAudioSource(song, quality) {
            const { source, spec, musicInfo } = music(song, 'musicUrl');
            const requested = ({ standard: '128k', higher: '320k', exhigh: '320k', lossless: 'flac', hires: 'flac24bit' })[quality];
            const available = spec.qualitys || spec.qualities || [];
            const type = available.includes(requested) ? requested : available[0];
            if (!type) throw new Error('洛雪脚本未提供音质');
            const url = await onRequest({ source, action: 'musicUrl', info: { type, musicInfo } });
            if (typeof url !== 'string' || !url.startsWith('https://')) throw new Error('洛雪脚本未返回 HTTPS 地址');
            return { url, quality: ({ '128k': 'standard', '320k': 'higher', flac: 'lossless', flac24bit: 'hires' })[type] };
          }
        },
        'lyrics@1': {
          async getLyrics(song) {
            const { source, musicInfo } = music(song, 'lyric');
            const result = await onRequest({ source, action: 'lyric', info: { musicInfo } });
            return { lrc: result?.lyric ?? result?.lryic, translation: result?.tlyric ?? result?.tlryic, romanization: result?.rlyric };
          }
        }
      }
    });
  });
}
