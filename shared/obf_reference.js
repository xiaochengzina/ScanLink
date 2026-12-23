/* 标签二维码内容混淆（RC4 流加密 + Base32 输出）。
   定位：防路人，不防有心人——密钥能随解码页/皮肤被提取，这是对称混淆的固有边界。
   选 RC4 而非自造 XOR 的原因：15 行、零依赖、无分组填充问题，且是标准算法，
   解码页与皮肤各持一份也能逐字节对得上。
   输出只含 A-Z2-7（RFC 4648 字母表去填充），扫码枪和手机键盘仿真都不会吐乱码。 */
(function (root, factory) {
  if (typeof module === "object" && module.exports) module.exports = factory();
  else (root.LD = root.LD || {}).obf = factory();
})(typeof self !== "undefined" ? self : globalThis, function () {
  "use strict";

  const ALPHA = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  // 固定域分隔盐：没填密钥时也不会退化成「明文直通」
  const SALT = "wms-label-v1";

  const enc8 = (s) => (typeof TextEncoder !== "undefined" ? new TextEncoder().encode(s)
    : Buffer ? Buffer.from(s, "utf8") : null);
  const dec8 = (b) => (typeof TextDecoder !== "undefined" ? new TextDecoder().decode(b)
    : Buffer ? Buffer.from(b).toString("utf8") : null);

  /** RC4：用 key 生成 len 字节密钥流并与 data 异或（加解密同一函数） */
  function rc4Xor(data, keyBytes) {
    const S = new Uint8Array(256);
    for (let i = 0; i < 256; i++) S[i] = i;
    let j = 0;
    for (let i = 0; i < 256; i++) {
      j = (j + S[i] + keyBytes[i % keyBytes.length]) & 0xff;
      const t = S[i]; S[i] = S[j]; S[j] = t;
    }
    const out = new Uint8Array(data.length);
    let a = 0, b = 0;
    for (let k = 0; k < data.length; k++) {
      a = (a + 1) & 0xff;
      b = (b + S[a]) & 0xff;
      const t = S[a]; S[a] = S[b]; S[b] = t;
      out[k] = data[k] ^ S[(S[a] + S[b]) & 0xff];
    }
    return out;
  }

  function keyBytes(key) {
    const raw = enc8(SALT + "\u0000" + String(key == null ? "" : key));
    // 短密钥先经 RC4 自扩散，避免密钥太短导致密钥流早期高度相关
    return rc4Xor(raw, raw);
  }

  function b32(bytes) {
    let bits = 0, acc = 0, out = "";
    for (let i = 0; i < bytes.length; i++) {
      acc = (acc << 8) | bytes[i];
      bits += 8;
      while (bits >= 5) { out += ALPHA[(acc >> (bits - 5)) & 31]; bits -= 5; }
    }
    if (bits) out += ALPHA[(acc << (5 - bits)) & 31];
    return out;
  }

  function unb32(s) {
    const clean = String(s).toUpperCase().replace(/[^A-Z2-7]/g, "");
    let bits = 0, acc = 0;
    const out = [];
    for (let i = 0; i < clean.length; i++) {
      const v = ALPHA.indexOf(clean[i]);
      if (v < 0) continue;
      acc = (acc << 5) | v; bits += 5;
      if (bits >= 8) { out.push((acc >> (bits - 8)) & 0xff); bits -= 8; }
    }
    return new Uint8Array(out);
  }

  /** 明文 → Base32 密文 */
  function encrypt(text, key) {
    const data = enc8(String(text == null ? "" : text));
    return b32(rc4Xor(data, keyBytes(key)));
  }

  /** Base32 密文 → 明文；密钥错会解出乱码，由调用方按字段格式判定 */
  function decrypt(code, key) {
    return dec8(rc4Xor(unb32(code), keyBytes(key)));
  }

  return { encrypt, decrypt, ALPHA, b32, unb32 };
});
