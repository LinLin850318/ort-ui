#!/usr/bin/env node
/*
 * Headless test for the self-written WebView RFB client
 * (app/src/main/assets/qemu/webvnc/rfb.js).
 *
 * Stubs just enough DOM/WebSocket to drive a synthetic RFB 3.8 session with a
 * raw framebuffer update, then checks the decoded pixels.
 *
 *   node scripts/qemu/test-webvnc.js
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

let socket = null;
class FakeWebSocket {
  constructor(url) {
    this.url = url;
    this.readyState = 1;
    this.sent = [];
    socket = this;
  }
  send(bytes) {
    this.sent.push(Buffer.from(bytes));
  }
  close() {}
}
FakeWebSocket.OPEN = 1;
global.WebSocket = FakeWebSocket;
global.window = global;

const drawn = [];
const context = {
  createImageData: (w, h) => ({
    width: w,
    height: h,
    data: new Uint8ClampedArray(w * h * 4)
  }),
  putImageData: (img, dx, dy, sx, sy, sw, sh) => {
    const out = [];
    for (let row = 0; row < sh; row++) {
      for (let col = 0; col < sw; col++) {
        const i = ((sy + row) * img.width + sx + col) * 4;
        out.push(img.data[i], img.data[i + 1], img.data[i + 2], img.data[i + 3]);
      }
    }
    drawn.push({ sx, sy, sw, sh, data: out });
  },
  drawImage: () => {},
  getImageData: (x, y, w, h) => ({ data: new Uint8ClampedArray(w * h * 4) })
};

const canvas = {
  width: 0,
  height: 0,
  getContext: () => context,
  addEventListener: () => {},
  getBoundingClientRect: () => ({ left: 0, top: 0, width: 640, height: 480 })
};
const element = () => ({
  addEventListener: () => {},
  focus: () => {},
  textContent: '',
  style: {}
});
global.document = {
  getElementById: (id) => (id === 'screen' ? canvas : element())
};
global.location = { search: '?port=1234' };

const script = fs.readFileSync(
  path.join(__dirname, '..', '..', 'app', 'src', 'main', 'assets', 'qemu', 'webvnc', 'rfb.js'),
  'utf8'
);
vm.runInThisContext(script, { filename: 'rfb.js' });
assert.ok(socket, 'rfb.js must open a WebSocket');

function feed(buffer) {
  socket.onmessage({
    data: buffer.buffer.slice(buffer.byteOffset, buffer.byteOffset + buffer.byteLength)
  });
}

// 1. server greeting
feed(Buffer.from('RFB 003.008\n'));
assert.strictEqual(socket.sent[0].toString(), 'RFB 003.008\n');

// 2. security types: one type, None (1)
feed(Buffer.from([1, 1]));
assert.deepStrictEqual([...socket.sent[1]], [1]);

// 3. SecurityResult = 0
feed(Buffer.from([0, 0, 0, 0]));

// 4. ServerInit: 4x2, 16-byte pixel format, empty name
const init = Buffer.alloc(24);
init.writeUInt16BE(4, 0);
init.writeUInt16BE(2, 2);
feed(init);
assert.strictEqual(canvas.width, 4);
assert.strictEqual(canvas.height, 2);
// shared flag, SetPixelFormat (20 bytes) and SetEncodings (5 encodings, 24 bytes) were sent
const afterInit = socket.sent.slice(2);
assert.strictEqual(afterInit[0].length, 1);
assert.strictEqual(afterInit[1].length, 20);
assert.strictEqual(afterInit[2].length, 24);
assert.strictEqual(afterInit[3][0], 3, 'FramebufferUpdateRequest');

// 5. FramebufferUpdate: one raw 2x1 rect at (1,0), red and green pixels
const header = Buffer.alloc(16);
header[0] = 0; // message type
header[1] = 0;
header.writeUInt16BE(1, 2); // one rect
header.writeUInt16BE(1, 4); // x
header.writeUInt16BE(0, 6); // y
header.writeUInt16BE(2, 8); // w
header.writeUInt16BE(1, 10); // h
header.writeInt32BE(0, 12); // raw encoding
const pixels = Buffer.from([0, 0, 255, 0, 0, 255, 0, 0]); // BGRX: red, green
feed(Buffer.concat([header, pixels]));

assert.strictEqual(drawn.length, 1, 'one rect should be drawn');
assert.strictEqual(drawn[0].sx, 1);
assert.strictEqual(drawn[0].sw, 2);
assert.deepStrictEqual(drawn[0].data.slice(0, 8), [255, 0, 0, 255, 0, 255, 0, 255]);

// 6. another request was sent for the next update
assert.strictEqual(socket.sent[socket.sent.length - 1][0], 3);

console.log('WebVNC RFB client: OK (handshake, ServerInit, raw pixels, next request)');
