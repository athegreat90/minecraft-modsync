# Roboto

Self-hosted copy of the official [Roboto](https://fonts.google.com/specimen/Roboto) family (not Roboto Flex or Condensed),
licensed under the SIL Open Font License 1.1 (`OFL.txt`, copied unchanged).

| File | Subset | Bytes | SHA-256 |
|---|---|---|---|
| `roboto-latin.woff2` | latin (includes Spanish) | 43136 | `1404ca348bd75ef836f4dd8b6f2cc719458642d1237c368296b2fc652dca47dc` |
| `roboto-latin-ext.woff2` | latin-ext | 29392 | `cedb374b05a35034cf96db185db4eeb8f8ce49e1a56197673702ff11b5533d6e` |
| `OFL.txt` | license | 4394 | `061402327a96aadb0bfb694a960ed289ecd38d383e396243831ab81feb109c41` |

## Provenance

- Version string inside both binaries: `Version 3.015`. Upright variable font, weights 100 to 900.
- Downloaded 2026-12-08 from the Google Fonts distribution, release `v51`, as listed by
  `https://fonts.googleapis.com/css2?family=Roboto:wght@100..900&display=swap`:
  - latin: `https://fonts.gstatic.com/s/roboto/v51/KFO7CnqEu92Fr1ME7kSn66aGLdTylUAMa3yUBA.woff2`
  - latin-ext: `https://fonts.gstatic.com/s/roboto/v51/KFO7CnqEu92Fr1ME7kSn66aGLdTylUAMa3KUBGEe.woff2`
- License: `ofl/roboto/OFL.txt` of [google/fonts](https://github.com/google/fonts) at commit
  `1c627bfa375fc51cf86fabeca4f6e08a95f0aa5c`.
- Sources: <https://github.com/googlefonts/roboto-classic>.

Nothing downloads these files at build or run time.

## Updating

Request the CSS address above with a current browser user agent, download its `latin` and `latin-ext` files over the ones
here, copy the `unicode-range` values into `../../_fonts.scss`, and update this table. Angular hashes the emitted file
names, so browsers pick up the new files without further changes.
