# Optional browser decoders

The viewer tries the browser's own image decoder first. It loads these unmodified modules from the same site only if the browser can't display the original. The decoded preview is for viewing; the image link still points to the original bytes.

* `heif/`: libheif-js 1.23.7 under the LGPL, including licenses for the components in its bundled build. [Exact npm package](https://www.npmjs.com/package/libheif-js/v/1.23.7), [exact wrapper and build source](https://github.com/catdad-experiments/libheif-js/commit/58e826020e6d52021d9351427a4c037cbc554212). The module can be replaced independently of the viewer. [libheif source](https://github.com/strukturag/libheif).
* `jxl/`: the decode-only files from @jsquash/jxl 1.3.0. [Exact npm package](https://www.npmjs.com/package/@jsquash/jxl/v/1.3.0). [Exact build source](https://github.com/jamsinclair/jSquash/commit/1b1964194611ece3ec984ab91c04726d1088f05e), [libjxl source and license](https://github.com/libjxl/libjxl).
