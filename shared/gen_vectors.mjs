// Cross-language conformance vectors, generated from the upstream obf.js.
// Source: http://driftlet.cn/obf.js   Regenerate: node gen_vectors.mjs
import obf from "./obf_reference.js";

const texts = [
  "S:SN001",
  "S:SN001|P:1299|M:i5-12400F",
  "S:序列号-01|N:备注 中文符号|G:RTX3060",
  "A:x|B:y|C:c",
  "?nocolon",
  "ABC:1",
  "ABCD:1",
  "S:1||P:2",
  "",
  "x".repeat(200),
  "价格:12",
  "S:a:b:c",
  "N:tab\there",
  "S:\u00e9\u00e8\u00ea",
];

const keys = ["wms-label-default", "", "key-with-dash_123", "\u77ed", "a"];

const vectors = [];
for (const text of texts) {
  for (const key of keys) {
    const cipher = obf.encrypt(text, key);
    const back = obf.decrypt(cipher, key);
    vectors.push({
      text,
      key,
      cipher,
      roundtrip_ok: back === text,
      // decrypting with the wrong key must be detectable, not throw
      wrong_key: obf.decrypt(cipher, "definitely-wrong"),
    });
  }
}

// Base32 edge cases: every length 0..24 bytes, MSB-first, unpadded.
const b32 = [];
for (let n = 0; n <= 24; n++) {
  const bytes = new Uint8Array(n);
  for (let i = 0; i < n; i++) bytes[i] = (i * 37 + 11) & 0xff;
  const enc = obf.b32(bytes);
  const dec = obf.unb32(enc);
  b32.push({
    n,
    hex: Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join(""),
    enc,
    back: Array.from(dec, (b) => b.toString(16).padStart(2, "0")).join(""),
  });
}

// unb32 must ignore anything outside the alphabet.
const noisy = [
  "s:n001",
  "AB=CDE",
  "1234",
  "ME\u003d\u003d",
  "  NBUQ  \n",
  "\u4e2d\u6587",
];
const strip = noisy.map((s) => ({
  input: s,
  output: Array.from(obf.unb32(s), (b) => b.toString(16).padStart(2, "0")).join(""),
}));

import { writeFileSync } from "node:fs";
writeFileSync(
  new URL("./vectors.json", import.meta.url),
  JSON.stringify({ algo: "rc4+base32", salt: "wms-label-v1", vectors, b32, strip }, null, 2)
);
console.log("vectors:", vectors.length, "b32:", b32.length, "strip:", strip.length);
console.log("sample cipher:", vectors[0].cipher, "->", vectors[0].roundtrip_ok);
