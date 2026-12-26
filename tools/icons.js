// Turns launcher/icons/*.svg into the .ico files the exe carries. Run with Node and Playwright after changing an SVG:
//   node tools/icons.js
const fs = require('fs');
const path = require('path');
const { chromium } = require('playwright');

const SIZES = [16, 20, 24, 32, 40, 48, 64, 128, 256];
const dir = path.join(__dirname, '..', 'launcher', 'icons');

(async () => {
  const browser = await chromium.launch();
  const page = await browser.newPage({ deviceScaleFactor: 1 });
  for (const name of ['app', 'file']) {
    const svg = fs.readFileSync(path.join(dir, name + '.svg'), 'utf8');
    const images = [];
    for (const size of SIZES) {
      await page.setViewportSize({ width: size, height: size });
      await page.setContent(`<style>html,body{margin:0;background:transparent}svg{display:block;width:${size}px;height:${size}px}</style>${svg}`);
      images.push(await page.screenshot({ omitBackground: true }));
    }
    // An .ico file is a small directory followed by one PNG per size.
    const header = Buffer.alloc(6 + 16 * images.length);
    header.writeUInt16LE(1, 2);
    header.writeUInt16LE(images.length, 4);
    let offset = header.length;
    images.forEach((png, i) => {
      const at = 6 + 16 * i;
      header.writeUInt8(SIZES[i] % 256, at);
      header.writeUInt8(SIZES[i] % 256, at + 1);
      header.writeUInt16LE(1, at + 4);
      header.writeUInt16LE(32, at + 6);
      header.writeUInt32LE(png.length, at + 8);
      header.writeUInt32LE(offset, at + 12);
      offset += png.length;
    });
    fs.writeFileSync(path.join(dir, name + '.ico'), Buffer.concat([header, ...images]));
    fs.writeFileSync(path.join(dir, name + '.png'), images[images.length - 1]);
  }
  await browser.close();
})();
