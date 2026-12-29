const MAX_ORIGINAL = 25 * 1024 * 1024;
const MAX_OVERHEAD = 16 * 1024;
const MAX_BOOK = MAX_ORIGINAL + MAX_OVERHEAD;

export function downloadParams(page) {
  if (!page.search) return null;
  const url = new URL(page.searchParams.get('url') ?? '');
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
  const name = decodeURIComponent(page.hash.slice(1)).replace(/[\x00-\x1f\x7f/\\:\u202a-\u202e\u2066-\u2069]/g, '_');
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

const mimeByExt = { heic: 'image/heic', heif: 'image/heif', hif: 'image/heif', avif: 'image/avif', jxl: 'image/jxl', ico: 'image/vnd.microsoft.icon' };

async function fileType(blob) {
  const p = new Uint8Array(await blob.slice(0, 64).arrayBuffer());
  if (p[0] === 0xff && p[1] === 0x0a || p[4] === 0x4a && p[5] === 0x58 && p[6] === 0x4c && p[7] === 0x20) return 'jxl';
  if (p[0] === 0 && p[1] === 0 && p[2] === 1 && p[3] === 0) return 'ico';
  const header = new TextDecoder('ascii').decode(p);
  if (header.slice(4, 8) !== 'ftyp') return '';
  if (/avif|avis/.test(header.slice(8))) return 'avif';
  if (/hei[cxs]|hevc|hevx/.test(header.slice(8))) return 'heic';
  return 'heif';
}

export async function decodedPreview(blob, ext) {
  const bytes = await blob.arrayBuffer();
  let pixels;
  if (ext === 'jxl') {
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
  image.src = originalUrl;
  try { await image.decode(); }
  catch {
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
  full.hidden = false;
  loading.hidden = false;
  let blob, name;
  try {
    blob = await extractOriginal(params, fetch, (loaded, total) => { progress.max = total; progress.value = loaded; });
    progress.removeAttribute('value');
    progress.setAttribute('aria-label', 'Opening original image');
    const ext = await fileType(blob) || params.name?.split('.').at(-1)?.toLowerCase();
    name = params.name || (ext ? `original.${ext}` : 'original-image');
    await viewOriginal(blob, name, ext);
  } catch {
    message.textContent = blob ? 'This browser could not display the original image.' : 'The original could not be loaded. Download the EPUB and unzip it to recover the image.';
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
