# Optional browser decoders

The viewer tries the browser's own image decoder first. It loads these unmodified modules from the same site only if the browser can't display the original. The decoded preview is for viewing; the image link still points to the original bytes.

* `heif/`: libheif-js 1.23.7 under the LGPL, including licenses for the components in its bundled build. [Exact npm package](https://www.npmjs.com/package/libheif-js/v/1.23.7), [build repository](https://github.com/catdad-experiments/libheif-js). The module can be replaced independently of the viewer. [libheif source](https://github.com/strukturag/libheif).
* `jxl/`: the decode-only files from @jsquash/jxl 1.3.0. [Exact npm package](https://www.npmjs.com/package/@jsquash/jxl/v/1.3.0). [Build sources](https://github.com/jamsinclair/jSquash), [libjxl source and license](https://github.com/libjxl/libjxl).
