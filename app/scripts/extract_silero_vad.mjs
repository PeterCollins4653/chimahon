#!/usr/bin/env node
/**
 * Extracts the 16 kHz float32 weights verbatim from the official MIT-licensed
 * Silero VAD v6.3 ONNX model (`snakers4/silero-vad`) into a compact binary
 * asset for Chimahon's zero-dependency Kotlin SileroVad scorer.
 *
 * Upstream source:
 *   https://github.com/snakers4/silero-vad/blob/master/src/silero_vad/data/silero_vad.onnx
 * Upstream license: MIT License (Copyright (c) 2020-present Silero Team)
 *
 * Usage:
 *   node app/scripts/extract_silero_vad.mjs <path/to/silero_vad.onnx> [output.bin]
 *   node app/scripts/extract_silero_vad.mjs --verify <path/to/silero_vad.onnx> [output.bin]
 */

import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const EXPECTED_ONNX_SHA256 =
  'f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31';

const MAGIC = Buffer.from('SVAD', 'ascii');
const FORMAT_VERSION = 1; // v1 = little-endian IEEE-754 float32 weights in fixed tensor order

// Exact 16 kHz tensor order expected by SileroVad.kt (14 tensors; STFT basis is
// omitted because it equals the exact periodic Hann-windowed 256-point FFT).
const TENSOR_SPEC = [
  ['16k/encoder.0.reparam_conv.weight', 128 * 129 * 3],
  ['16k/encoder.0.reparam_conv.bias', 128],
  ['16k/encoder.1.reparam_conv.weight', 64 * 128 * 3],
  ['16k/encoder.1.reparam_conv.bias', 64],
  ['16k/encoder.2.reparam_conv.weight', 64 * 64 * 3],
  ['16k/encoder.2.reparam_conv.bias', 64],
  ['16k/encoder.3.reparam_conv.weight', 128 * 64 * 3],
  ['16k/encoder.3.reparam_conv.bias', 128],
  ['16k/decoder.rnn.weight_ih', 512 * 128],
  ['16k/decoder.rnn.weight_hh', 512 * 128],
  ['16k/decoder.rnn.bias_ih', 512],
  ['16k/decoder.rnn.bias_hh', 512],
  ['16k/decoder.decoder.2.weight', 128],
  ['16k/decoder.decoder.2.bias', 1],
];

function readVarint(buf, pos) {
  let result = 0n;
  let shift = 0n;
  while (true) {
    const byte = buf[pos++];
    result |= BigInt(byte & 0x7f) << shift;
    if ((byte & 0x80) === 0) break;
    shift += 7n;
  }
  return [Number(result), pos];
}

function parseFields(buf, start, end) {
  const fields = [];
  let pos = start;
  while (pos < end) {
    const [tag, p1] = readVarint(buf, pos);
    const fn = tag >> 3;
    const wt = tag & 7;
    if (wt === 0) {
      const [val, p2] = readVarint(buf, p1);
      fields.push([fn, wt, val]);
      pos = p2;
    } else if (wt === 1) {
      fields.push([fn, wt, buf.subarray(p1, p1 + 8)]);
      pos = p1 + 8;
    } else if (wt === 2) {
      const [len, p2] = readVarint(buf, p1);
      fields.push([fn, wt, buf.subarray(p2, p2 + len)]);
      pos = p2 + len;
    } else if (wt === 5) {
      fields.push([fn, wt, buf.subarray(p1, p1 + 4)]);
      pos = p1 + 4;
    } else {
      throw new Error(`Unsupported protobuf wire type ${wt}`);
    }
  }
  return fields;
}

function collectInitializers(graphBuf, out) {
  for (const [fn, , val] of parseFields(graphBuf, 0, graphBuf.length)) {
    if (fn === 5) {
      let name = '';
      let raw = null;
      for (const [tfn, , tv] of parseFields(val, 0, val.length)) {
        if (tfn === 8) name = tv.toString('utf8');
        if (tfn === 9) raw = tv;
      }
      if (name && raw) out.set(name, raw);
    } else if (fn === 1) {
      for (const [nfn, , nv] of parseFields(val, 0, val.length)) {
        if (nfn === 5) {
          for (const [afn, , av] of parseFields(nv, 0, nv.length)) {
            if (afn === 6) collectInitializers(av, out);
          }
        }
      }
    }
  }
}

function buildBinary(onnxBuf) {
  const sha = crypto.createHash('sha256').update(onnxBuf).digest('hex');
  if (sha !== EXPECTED_ONNX_SHA256) {
    throw new Error(
      `Unexpected silero_vad.onnx SHA-256: ${sha} (expected ${EXPECTED_ONNX_SHA256})`,
    );
  }

  let rootGraph = null;
  for (const [fn, , val] of parseFields(onnxBuf, 0, onnxBuf.length)) {
    if (fn === 7) rootGraph = val;
  }
  if (!rootGraph) throw new Error('ONNX root graph not found');

  const tensors = new Map();
  collectInitializers(rootGraph, tensors);

  const header = Buffer.alloc(8);
  MAGIC.copy(header, 0);
  header.writeUInt32LE(FORMAT_VERSION, 4);

  const chunks = [header];
  for (const [name, expectedCount] of TENSOR_SPEC) {
    const raw = tensors.get(name);
    if (!raw) throw new Error(`Missing tensor ${name}`);
    if (raw.length !== expectedCount * 4) {
      throw new Error(`Tensor ${name} byte length ${raw.length} != ${expectedCount * 4}`);
    }
    chunks.push(Buffer.from(raw));
  }
  return Buffer.concat(chunks);
}

const args = process.argv.slice(2);
const verifyOnly = args[0] === '--verify';
const positional = verifyOnly ? args.slice(1) : args;
const inputPath = positional[0];
const outputPath =
  positional[1] ||
  path.resolve('app/src/main/assets/vad/silero_vad_16k.bin');

if (!inputPath) {
  console.error(
    'Usage: node app/scripts/extract_silero_vad.mjs [--verify] <silero_vad.onnx> [output.bin]',
  );
  process.exit(1);
}

const binary = buildBinary(fs.readFileSync(inputPath));
const outSha = crypto.createHash('sha256').update(binary).digest('hex');

if (verifyOnly) {
  const existing = fs.readFileSync(outputPath);
  if (!binary.equals(existing)) {
    console.error(`Mismatch: ${outputPath} does not match extracted weights`);
    process.exit(1);
  }
  console.log(`Verified ${outputPath} (${binary.length} bytes, sha256=${outSha})`);
} else {
  fs.mkdirSync(path.dirname(outputPath), { recursive: true });
  fs.writeFileSync(outputPath, binary);
  console.log(`Wrote ${outputPath} (${binary.length} bytes, sha256=${outSha})`);
}
