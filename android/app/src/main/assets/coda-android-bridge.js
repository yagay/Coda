function androidBridge(transport, setup) {
  const timers = new Map();
  const calls = new Map();
  let nextCall = 1;
  function encode(value) {
    if (value instanceof ArrayBuffer) value = new Uint8Array(value);
    if (ArrayBuffer.isView(value)) {
      const bytes = new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
      let hex = '';
      for (const byte of bytes) hex += byte.toString(16).padStart(2, '0');
      return { $bytes: hex };
    }
    return value;
  }
  function decode(key, value) {
    if (!value || typeof value.$bytes !== 'string') return value;
    const bytes = new Uint8Array(value.$bytes.length / 2);
    for (let i = 0; i < bytes.length; i++) bytes[i] = parseInt(value.$bytes.slice(i * 2, i * 2 + 2), 16);
    return bytes;
  }
  function request(method, args) {
    const reply = JSON.parse(transport(JSON.stringify([method, args], (_, value) => encode(value))), decode);
    if (reply.error) throw Object.assign(new Error(reply.error.message), reply.error);
    return reply.value;
  }
  setup.device = Object.freeze(setup.device);
  const native = {
    setup,
    sync(method, args) {
      if (method === 'timer') {
        timers.set(args[0], Date.now() + Math.min(args[1], 2147483647));
        return;
      }
      return request(method, args);
    },
    async(method, id, args) {
      Promise.resolve().then(() => request(method, args)).then(
        value => globalThis.__coda_settle__(id, true, value),
        error => globalThis.__coda_settle__(id, false, error)
      );
    },
    settle(id, ok, value) {
      const call = calls.get(id);
      if (!call) return;
      calls.delete(id);
      if (ok) call.resolve(JSON.parse(value));
      else call.reject(Object.assign(new Error(value.message), value));
    }
  };
  globalThis.__coda_native__ = Object.freeze(native);
  globalThis.__codaPump = function () {
    let next;
    for (const entry of timers) if (!next || entry[1] < next[1]) next = entry;
    if (!next) return false;
    request('timer.wait', [Math.max(0, next[1] - Date.now())]);
    timers.delete(next[0]);
    globalThis.__coda_timer__(next[0]);
    return true;
  };
  return function (start, ...args) {
    return new Promise((resolve, reject) => {
      const id = nextCall++;
      calls.set(id, { resolve, reject });
      start(id, ...args);
    });
  };
}
