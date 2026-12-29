const MAX_ORIGINAL = 25 * 1024 * 1024;
const MAX_OVERHEAD = 16 * 1024;
const MAX_BOOK = MAX_ORIGINAL + MAX_OVERHEAD;
// BMP, TIFF and DNG are stored by Are.na as they are, as image blocks on its image host.
const IMAGE_HOST = 'https://d2w9rnfcy7mm78.cloudfront.net';
const MAX_DIRECT = 200 * 1024 * 1024;

function cleanName(page) {
  return decodeURIComponent(page.hash.slice(1)).replace(/[\x00-\x1f\x7f/\\:\u202a-\u202e\u2066-\u2069]/g, '_');
}

export function downloadParams(page) {
  if (!page.search) return null;
  const url = new URL(page.searchParams.get('url') ?? '');
  if (url.origin === IMAGE_HOST) {
    if (url.username || url.password || url.hash || page.searchParams.has('range') ||
        !/^\/\d+\/original_[0-9a-f]+\.(bmp|tiff?)$/i.test(url.pathname)) throw new Error('Invalid image URL');
    const name = cleanName(page);
    return { url, direct: true, name: /\.(bmp|tiff?|dng)$/i.test(name) && name.length < 255 ? name : '' };
  }
  if (url.origin !== 'https://attachments.are.na' || url.username || url.password || url.hash || !/\.epub$/i.test(url.pathname)) {
    throw new Error('Invalid attachment URL');
  }
  const range = /^(\d{1,8})-(\d{1,8})$/.exec(page.searchParams.get('range') ?? '');
  if (!range) throw new Error('Invalid byte range');
  const [, a, b] = range;
  const start = Number(a);
  const end = Number(b);
  if (start < 1 || start > MAX_OVERHEAD || end < start || end >= MAX_BOOK || end - start + 1 > MAX_ORIGINAL) {
    throw new Error('Byte range out of bounds');
  }
  const name = cleanName(page);
  return { url, start, end, name: /\.(heic|heif|hif|avif|jxl|ico)$/i.test(name) && name.length < 255 ? name : '' };
}

async function readSlice(response, start, end, limit, progress) {
  const declared = response.headers.get('Content-Length');
  if ((declared !== null && Number(declared) > limit) || !response.body) throw new Error('Attachment too large');
  const reader = response.body.getReader();
  const parts = [];
  let offset = 0;
  progress(0, end + 1);
  try {
    while (offset <= end) {
      const { value, done } = await reader.read();
      if (done) throw new Error('Truncated attachment');
      const next = offset + value.byteLength;
      if (next > limit) throw new Error('Attachment too large');
      const from = Math.max(start - offset, 0);
      const to = Math.min(end + 1 - offset, value.byteLength);
      if (from < to) parts.push(value.slice(from, to));
      offset = next;
      progress(Math.min(offset, end + 1), end + 1);
    }
    if (limit === end + 1) {
      const { done } = await reader.read();
      if (!done) throw new Error('Unexpected response size');
    }
  } finally { await reader.cancel().catch(() => {}); }
  return new Blob(parts, { type: 'application/octet-stream' });
}

export async function extractOriginal(params, fetcher = fetch, progress = () => {}) {
  const { url, start, end } = params;
  if (params.direct) {
    const response = await fetcher(url, { credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer' });
    const length = Number(response.headers.get('Content-Length'));
    if (response.status !== 200 || length > MAX_DIRECT || !response.body) {
      await response.body?.cancel().catch(() => {});
      throw new Error('Unexpected image response');
    }
    const parts = [];
    let loaded = 0;
    for await (const part of chunks(response.body)) {
      loaded += part.byteLength;
      if (loaded > MAX_DIRECT) throw new Error('Image too large');
      parts.push(part);
      if (length) progress(Math.min(loaded, length), length);
    }
    return new Blob(parts, { type: 'application/octet-stream' });
  }
  const size = end - start + 1;
  const response = await fetcher(url, {
    headers: { Range: `bytes=${start}-${end}` }, credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer',
  });
  if (response.status === 206) {
    const range = /^bytes (\d+)-(\d+)\/(\d+)$/.exec(response.headers.get('Content-Range') ?? '');
    if (range && +range[1] === start && +range[2] === end && +range[3] > end && +range[3] <= MAX_BOOK) {
      return readSlice(response, 0, size - 1, size, progress);
    }
  } else if (response.status === 200) {
    return readSlice(response, start, end, MAX_BOOK, progress);
  }
  await response.body?.cancel().catch(() => {});
  throw new Error('Unexpected attachment response');
}

async function* chunks(stream) {
  const reader = stream.getReader();
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) return;
      yield value;
    }
  } finally { await reader.cancel().catch(() => {}); }
}

// DNG is TIFF with a DNGVersion tag (50706) in its first directory. The file name cannot tell:
// cam.are.na has to upload DNG as .tiff.
export async function isDng(blob) {
  const head = new DataView(await blob.slice(0, 8).arrayBuffer());
  if (head.byteLength < 8) return false;
  const order = head.getUint16(0);
  const little = order === 0x4949;
  if ((!little && order !== 0x4d4d) || head.getUint16(2, little) !== 42) return false;
  const at = head.getUint32(4, little);
  const count = new DataView(await blob.slice(at, at + 2).arrayBuffer());
  if (count.byteLength < 2) return false;
  const entries = new DataView(await blob.slice(at + 2, at + 2 + count.getUint16(0, little) * 12).arrayBuffer());
  for (let i = 0; i + 12 <= entries.byteLength; i += 12) if (entries.getUint16(i, little) === 50706) return true;
  return false;
}

const mimeByExt = { bmp: 'image/bmp', tif: 'image/tiff', tiff: 'image/tiff', dng: 'image/x-adobe-dng', heic: 'image/heic', heif: 'image/heif', hif: 'image/heif', avif: 'image/avif', jxl: 'image/jxl', ico: 'image/vnd.microsoft.icon' };

async function fileType(blob) {
  const p = new Uint8Array(await blob.slice(0, 64).arrayBuffer());
  if (p[0] === 0xff && p[1] === 0x0a || p[4] === 0x4a && p[5] === 0x58 && p[6] === 0x4c && p[7] === 0x20) return 'jxl';
  if (p[0] === 0 && p[1] === 0 && p[2] === 1 && p[3] === 0) return 'ico';
  if (p[0] === 0x42 && p[1] === 0x4d) return 'bmp';
  if (p[0] === 0x49 && p[1] === 0x49 && p[2] === 42 && p[3] === 0 || p[0] === 0x4d && p[1] === 0x4d && p[2] === 0 && p[3] === 42) {
    return await isDng(blob) ? 'dng' : 'tif';
  }
  const header = new TextDecoder('ascii').decode(p);
  if (header.slice(4, 8) !== 'ftyp') return '';
  if (/avif|avis/.test(header.slice(8))) return 'avif';
  if (/hei[cxs]|hevc|hevx/.test(header.slice(8))) return 'heic';
  return 'heif';
}

function script(path) {
  return new Promise((resolve, reject) => {
    const element = document.createElement('script');
    element.src = new URL(path, import.meta.url).href;
    element.onload = resolve;
    element.onerror = () => reject(new Error('Decoder could not be loaded'));
    document.head.append(element);
  });
}

async function decodeDng(bytes) {
  const { default: LibRaw } = await import('./codecs/libraw/index.js');
  const raw = new LibRaw();
  const broken = new Promise((_, reject) => { raw.worker.onerror = () => reject(new Error('Decoder could not be loaded')); });
  try {
    return await Promise.race([broken, (async () => {
      await raw.open(new Uint8Array(bytes), { useCameraWb: true, outputColor: 1, outputBps: 8 });
      const { width, height, colors, data } = await raw.imageData() ?? {};
      if (!width || !height || width * height > 80_000_000 || data.length !== width * height * colors) throw new Error('Image decode failed');
      const rgba = new Uint8ClampedArray(width * height * 4);
      for (let from = 0, to = 0; to < rgba.length; from += colors, to += 4) {
        rgba[to] = data[from];
        rgba[to + 1] = data[from + (colors > 1 ? 1 : 0)];
        rgba[to + 2] = data[from + (colors > 2 ? 2 : 0)];
        rgba[to + 3] = 255;
      }
      return { width, height, data: rgba };
    })()]);
  } finally { raw.dispose(); }
}

async function decodeTiff(bytes) {
  if (!globalThis.UTIF) {
    await script('./codecs/tiff/pako_inflate.min.js');
    await script('./codecs/tiff/UTIF.js');
  }
  const { UTIF } = globalThis;
  // The first directory is the main image; later ones are pages or thumbnails.
  const [first] = UTIF.decode(bytes);
  const width = first?.t256?.[0], height = first?.t257?.[0];
  if (!width || !height || width * height > 80_000_000) throw new Error('Image too large to display');
  UTIF.decodeImage(bytes, first);
  return { width, height, data: UTIF.toRGBA8(first) };
}

export async function decodedPreview(blob, ext) {
  const bytes = await blob.arrayBuffer();
  let pixels;
  if (ext === 'dng') {
    pixels = await decodeDng(bytes);
  } else if (ext === 'tif' || ext === 'tiff') {
    pixels = await decodeTiff(bytes);
  } else if (ext === 'jxl') {
    const { default: decode } = await import('./codecs/jxl/decode.js');
    pixels = await decode(bytes);
  } else if (ext === 'heic' || ext === 'heif' || ext === 'hif') {
    const { default: createHeif } = await import('./codecs/heif/libheif-bundle.mjs');
    const heif = await createHeif();
    const images = new heif.HeifDecoder().decode(new Uint8Array(bytes));
    try {
      if (!images.length) throw new Error('No image');
      const first = images[0];
      const width = first.get_width();
      const height = first.get_height();
      if (!width || !height || width * height > 80_000_000) throw new Error('Image too large to display');
      pixels = new ImageData(width, height);
      await new Promise((resolve, reject) => first.display(pixels, data => data ? resolve() : reject(new Error('Image decode failed'))));
    } finally { for (const image of images) image.free(); }
  } else { throw new Error('No decoder'); }
  const { encodePixels } = await import('./pixel-png.js');
  return encodePixels(pixels);
}

async function viewOriginal(blob, name, ext) {
  const viewer = document.querySelector('#viewer');
  let image = document.querySelector('#image');
  const original = document.querySelector('#original');
  const typed = blob.slice(0, blob.size, mimeByExt[ext] ?? 'application/octet-stream');
  const originalUrl = URL.createObjectURL(typed);
  original.href = originalUrl;
  original.download = name;
  try {
    // Never hand a DNG to the browser: a native TIFF reader would show only its thumbnail.
    if (ext === 'dng') throw new Error('Needs the raw decoder');
    image.src = originalUrl;
    await image.decode();
  } catch {
    // Use a local decoder for browsers without native support. The link still saves the untouched input.
    // Firefox can preserve the failed native image request on the original element.
    const fallback = new Image();
    fallback.src = URL.createObjectURL(await decodedPreview(typed, ext));
    await fallback.decode();
    fallback.id = image.id;
    image.replaceWith(fallback);
    image = fallback;
  }
  image.alt = name;
  document.title = `${name} (${image.naturalWidth}×${image.naturalHeight})`;
  viewer.hidden = false;
  // The notice takes its own row, so the fitted image gets the height that is left.
  const notice = document.querySelector('#notice');
  // Safari names this menu item differently. Other iOS browsers carry no "Version/" token.
  if (navigator.vendor === 'Apple Computer, Inc.' && /Version\/[\d.]+ .*Safari\//.test(navigator.userAgent)) {
    document.querySelector('#save-label').textContent = 'Download Linked File';
  }
  notice.hidden = false;
  function updateFit() {
    const noticeHeight = notice.offsetHeight;
    document.documentElement.style.setProperty('--notice-height', `${noticeHeight}px`);
    const canZoom = image.naturalWidth > document.documentElement.clientWidth || image.naturalHeight > window.innerHeight - noticeHeight;
    viewer.classList.toggle('can-zoom', canZoom);
    if (!canZoom) viewer.classList.remove('actual');
  }
  window.addEventListener('resize', updateFit);
  document.querySelector('#dismiss').addEventListener('click', () => {
    notice.hidden = true; // Not stored: it returns on the next load.
    updateFit();
  });
  updateFit();
  original.addEventListener('click', event => {
    event.preventDefault();
    if (event.altKey) {
      // Save the unchanged source (not a decoded PNG preview) and keep the original filename.
      const save = document.createElement('a');
      save.href = original.href; save.download = name; save.click();
      return;
    }
    if (!viewer.classList.contains('can-zoom')) return;
    const rect = image.getBoundingClientRect();
    const x = (event.clientX - rect.left) / rect.width;
    const y = (event.clientY - rect.top) / rect.height;
    if (viewer.classList.toggle('actual')) {
      const enlarged = image.getBoundingClientRect();
      window.scrollTo(enlarged.left + window.scrollX + x * enlarged.width - event.clientX,
        enlarged.top + window.scrollY + y * enlarged.height - event.clientY);
    } else window.scrollTo(0, 0);
  });
}

async function download(page) {
  const loading = document.querySelector('#loading');
  const error = document.querySelector('#error');
  const message = document.querySelector('#message');
  const progress = document.querySelector('#progress');
  let params;
  try { params = downloadParams(page); }
  catch {
    error.hidden = false;
    message.textContent = 'This download link is incomplete or invalid. Open "Download original" from the Are.na block again.';
    return;
  }
  if (!params) { document.querySelector('#help').hidden = false; return; }
  const full = document.querySelector('#epub');
  full.href = params.url.href;
  full.hidden = !!params.direct;
  loading.hidden = false;
  let blob, name, ext;
  try {
    blob = await extractOriginal(params, fetch, (loaded, total) => { progress.max = total; progress.value = loaded; });
    progress.removeAttribute('value');
    progress.setAttribute('aria-label', 'Opening original image');
    ext = await fileType(blob) || params.name?.split('.').at(-1)?.toLowerCase();
    name = params.name || (ext ? `original.${ext}` : 'original-image');
    if (ext === 'dng') name = name.replace(/\.(tiff?|dng)$/i, '') + '.dng';
    await viewOriginal(blob, name, ext);
  } catch {
    message.textContent = blob ? 'This browser could not display the original image.'
      : params.direct ? 'The original could not be loaded. Open it from the Are.na block instead.'
        : 'The original could not be loaded. Download the EPUB and unzip it to recover the image.';
    if (blob) {
      const save = document.querySelector('#save');
      save.download = name || 'original-image';
      save.href = URL.createObjectURL(blob);
      save.hidden = false;
    }
    error.hidden = false;
  } finally { loading.hidden = true; }
}

if (typeof document !== 'undefined') download(new URL(location.href));
