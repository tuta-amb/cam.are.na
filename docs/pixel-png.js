// These are pixels decoded by our image codec, not a readback from a browser canvas.
// Encode them without requesting canvas access in privacy-hardened browsers.
const pngSignature = Uint8Array.of(137, 80, 78, 71, 13, 10, 26, 10);
const crcTable = Uint32Array.from({ length: 256 }, (_, value) => {
  for (let i = 0; i < 8; i++) value = value & 1 ? (value >>> 1) ^ 0xedb88320 : value >>> 1;
  return value >>> 0;
});

function chunk(kind, data) {
  const prefix = new Uint8Array(8);
  const view = new DataView(prefix.buffer);
  view.setUint32(0, data.length);
  prefix.set(new TextEncoder().encode(kind), 4);
  let crc = 0xffffffff;
  for (const byte of prefix.subarray(4)) crc = crcTable[(crc ^ byte) & 255] ^ (crc >>> 8);
  for (const byte of data) crc = crcTable[(crc ^ byte) & 255] ^ (crc >>> 8);
  const trailer = new Uint8Array(4);
  new DataView(trailer.buffer).setUint32(0, (crc ^ 0xffffffff) >>> 0);
  return [prefix, data, trailer];
}

export async function encodePixels({ width, height, data }) {
  const stride = width * 4;
  if (!Number.isInteger(width) || !Number.isInteger(height) || width <= 0 || height <= 0 ||
      width * height > 80_000_000 || data.length !== stride * height) throw new Error('Image too large to display');
  const header = new Uint8Array(13);
  const view = new DataView(header.buffer);
  view.setUint32(0, width);
  view.setUint32(4, height);
  header[8] = 8; // bits per component
  header[9] = 6; // RGBA
  let row = 0;
  const rows = new ReadableStream({ pull(controller) {
    if (row >= height) { controller.close(); return; }
    const scanline = new Uint8Array(stride + 1); // PNG filter type 0, followed by the original RGBA
    scanline.set(data.subarray(row * stride, (row + 1) * stride), 1);
    row++;
    controller.enqueue(scanline);
  } });
  const reader = rows.pipeThrough(new CompressionStream('deflate')).getReader();
  const parts = [pngSignature, ...chunk('IHDR', header)];
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      parts.push(...chunk('IDAT', value));
    }
  } finally { reader.releaseLock(); }
  parts.push(...chunk('IEND', new Uint8Array(0)));
  return new Blob(parts, { type: 'image/png' });
}
