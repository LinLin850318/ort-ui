/*
 * Self-written minimal RFB 3.8 client for the ORT-UI WebView display path.
 * Talks WebSocket to the app's local TCP bridge; no code from noVNC.
 * Supports None auth, 32bpp RGBX pixels, raw + CopyRect, DesktopSize,
 * RichCursor (-239) / XCursor (-240) shape parsing (cursor overlay).
 */
(function () {
  'use strict';

  var canvas = document.getElementById('screen');
  var ctx = canvas.getContext('2d');
  var cursorCanvas = document.getElementById('cursor');
  var cursorCtx = (cursorCanvas && cursorCanvas.getContext) ? cursorCanvas.getContext('2d') : null;
  var statusEl = document.getElementById('status');
  var keys = document.getElementById('keys');
  var params = new URLSearchParams(location.search);
  var port = params.get('port');

  var ws = null;
  var buffer = new Uint8Array(0);
  var state = 'version';
  var width = 0, height = 0;
  var image = null;
  var ready = false;
  var rectsLeft = 0;

  function setStatus(text) { statusEl.textContent = text; }

  function notify(kind, text) {
    try {
      if (kind === 'ready' && window.AndroidVnc) window.AndroidVnc.onReady();
      if (kind === 'error' && window.AndroidVnc) window.AndroidVnc.onError(text);
    } catch (e) { /* interface missing outside the app */ }
  }

  function fail(reason) {
    state = 'failed';
    setStatus('失败：' + reason);
    notify('error', reason);
    if (ws) { try { ws.close(); } catch (e) {} }
  }

  function append(data) {
    var next = new Uint8Array(buffer.length + data.length);
    next.set(buffer);
    next.set(data, buffer.length);
    buffer = next;
  }

  function take(n) {
    var out = buffer.subarray(0, n);
    buffer = buffer.subarray(n);
    return out;
  }

  function u16(bytes, offset) { return (bytes[offset] << 8) | bytes[offset + 1]; }
  function u32(bytes, offset) {
    return ((bytes[offset] << 24) | (bytes[offset + 1] << 16) |
      (bytes[offset + 2] << 8) | bytes[offset + 3]) >>> 0;
  }
  function i32(bytes, offset) { return (u32(bytes, offset) | 0); }

  function send(bytes) {
    if (ws && ws.readyState === WebSocket.OPEN) ws.send(new Uint8Array(bytes));
  }

  function sendPointer(x, y, mask) {
    send([5, mask, (x >> 8) & 255, x & 255, (y >> 8) & 255, y & 255]);
  }

  function sendKey(keysym, down) {
    send([4, down ? 1 : 0, 0, 0,
      (keysym >>> 24) & 255, (keysym >>> 16) & 255, (keysym >>> 8) & 255, keysym & 255]);
  }

  function requestUpdate(incremental) {
    send([3, incremental ? 1 : 0, 0, 0, 0, 0,
      (width >> 8) & 255, width & 255, (height >> 8) & 255, height & 255]);
  }

  function handleServerInit() {
    width = u16(buffer, 0);
    height = u16(buffer, 2);
    var nameLength = u32(buffer, 20);
    if (buffer.length < 24 + nameLength) return false;
    take(24 + nameLength);
    canvas.width = width;
    canvas.height = height;
    image = ctx.createImageData(width, height);
    for (var i = 3; i < image.data.length; i += 4) image.data[i] = 255;
    send([1]); // shared
    send([0, 0, 0, 0, 32, 24, 0, 1,
      0, 255, 0, 255, 0, 255,
      16, 8, 0, 0, 0, 0]); // SetPixelFormat
    // SetEncodings: raw, CopyRect, DesktopSize, RichCursor, XCursor
    send([2, 0, 0, 5,
      0, 0, 0, 0,
      0, 0, 0, 1,
      255, 255, 255, 33,
      255, 255, 255, 17,
      255, 255, 255, 16]);
    requestUpdate(false);
    state = 'normal';
    setStatus('已连接 ' + width + '×' + height);
    return true;
  }

  function drawRaw(x, y, w, h, pixels) {
    if (!image || x + w > width || y + h > height) return;
    var data = image.data;
    var p = 0;
    for (var row = 0; row < h; row++) {
      for (var col = 0; col < w; col++) {
        var dst = ((y + row) * width + x + col) * 4;
        data[dst] = pixels[p + 2];
        data[dst + 1] = pixels[p + 1];
        data[dst + 2] = pixels[p];
        data[dst + 3] = 255;
        p += 4;
      }
    }
    ctx.putImageData(image, 0, 0, x, y, w, h);
  }

  function drawCopy(x, y, w, h, sx, sy) {
    ctx.drawImage(canvas, sx, sy, w, h, x, y, w, h);
    if (image) {
      var snapshot = ctx.getImageData(x, y, w, h);
      for (var row = 0; row < h; row++) {
        var src = row * w * 4;
        var dst = ((y + row) * width + x) * 4;
        image.data.set(snapshot.data.subarray(src, src + w * 4), dst);
      }
    }
  }

  function resize(w, h) {
    width = w;
    height = h;
    canvas.width = w;
    canvas.height = h;
    image = ctx.createImageData(w, h);
    for (var i = 3; i < image.data.length; i += 4) image.data[i] = 255;
  }

  function drawCursor(w, h, pixels, hotspotX, hotspotY) {
    if (!cursorCtx || w <= 0 || h <= 0) return;
    cursorCanvas.width = w;
    cursorCanvas.height = h;
    cursorCtx.clearRect(0, 0, w, h);
    var imageData = cursorCtx.createImageData(w, h);
    for (var i = 0; i < w * h; i++) {
      var src = i * 4;
      var dst = i * 4;
      imageData.data[dst] = pixels[src + 2];
      imageData.data[dst + 1] = pixels[src + 1];
      imageData.data[dst + 2] = pixels[src];
      imageData.data[dst + 3] = pixels[src + 3];
    }
    cursorCtx.putImageData(imageData, 0, 0);
    cursorCanvas.style.left = hotspotX + 'px';
    cursorCanvas.style.top = hotspotY + 'px';
  }

  function skipRichCursor(w, h) {
    var maskRow = Math.ceil(w / 8);
    var payload = w * h * 4 + maskRow * h;
    if (buffer.length < 12 + payload) return false;
    take(12);
    var pixels = take(w * h * 4);
    var mask = take(maskRow * h);
    var copy = new Uint8Array(pixels);
    for (var row = 0; row < h; row++) {
      for (var col = 0; col < w; col++) {
        var bit = mask[row * maskRow + Math.floor(col / 8)] & (0x80 >> (col % 8));
        copy[(row * w + col) * 4 + 3] = bit ? 255 : 0;
      }
    }
    drawCursor(w, h, copy, 0, 0);
    return true;
  }

  function skipXCursor(w, h) {
    var rowBytes = Math.ceil(w / 8);
    var payload = 12 + rowBytes * h * 2;
    if (buffer.length < 12 + payload) return false;
    take(12);
    var colors = take(12);
    var bitmap = take(rowBytes * h);
    var mask = take(rowBytes * h);
    var rgba = new Uint8Array(w * h * 4);
    function color16(bytes, offset) {
      var r = u16(bytes, offset), g = u16(bytes, offset + 2), b = u16(bytes, offset + 4);
      function ch(v) { return v <= 0xFF ? v : Math.round(v * 255 / 65535); }
      return [ch(r), ch(g), ch(b)];
    }
    var fg = color16(colors, 0);
    var bg = color16(colors, 6);
    for (var row = 0; row < h; row++) {
      for (var col = 0; col < w; col++) {
        var inked = bitmap[row * rowBytes + Math.floor(col / 8)] & (0x80 >> (col % 8));
        var opaque = mask[row * rowBytes + Math.floor(col / 8)] & (0x80 >> (col % 8));
        var dst = (row * w + col) * 4;
        var c = inked ? fg : bg;
        rgba[dst] = c[0]; rgba[dst + 1] = c[1]; rgba[dst + 2] = c[2];
        rgba[dst + 3] = opaque ? 255 : 0;
      }
    }
    drawCursor(w, h, rgba, 0, 0);
    return true;
  }

  function parseRect() {
    if (buffer.length < 12) return false;
    var x = u16(buffer, 0), y = u16(buffer, 2), w = u16(buffer, 4), h = u16(buffer, 6);
    var encoding = i32(buffer, 8);
    if (encoding === 0) {
      if (buffer.length < 12 + w * h * 4) return false;
      take(12);
      drawRaw(x, y, w, h, take(w * h * 4));
    } else if (encoding === 1) {
      if (buffer.length < 16) return false;
      take(12);
      var src = take(4);
      drawCopy(x, y, w, h, u16(src, 0), u16(src, 1));
    } else if (encoding === -239) {
      if (!skipRichCursor(w, h)) return false;
    } else if (encoding === -240) {
      if (!skipXCursor(w, h)) return false;
    } else if (encoding === 223) {
      take(12);
      resize(w, h);
    } else if (encoding === -223) {
      if (buffer.length < 14) return false;
      var screens = buffer[13];
      if (buffer.length < 14 + screens * 16) return false;
      take(12);
      take(2);
      take(screens * 16);
      resize(w, h);
    } else {
      fail('不支持的编码 ' + encoding);
      return false;
    }
    return true;
  }

  function pump() {
    while (true) {
      if (state === 'failed') return;
      if (state === 'version') {
        if (buffer.length < 12) return;
        var greeting = String.fromCharCode.apply(null, take(12));
        if (greeting.indexOf('RFB ') !== 0) { fail('不是 RFB 服务'); return; }
        send(new TextEncoder().encode('RFB 003.008\n'));
        state = 'security';
      } else if (state === 'security') {
        if (!buffer.length) return;
        if (buffer[0] === 0) {
          if (buffer.length < 5) return;
          take(1);
          var reasonLength = u32(buffer, 0);
          take(4);
          if (buffer.length < reasonLength) return;
          fail(new TextDecoder().decode(take(reasonLength)));
          return;
        }
        var count = buffer[0];
        if (buffer.length < 1 + count) return;
        take(1);
        var types = take(count);
        var hasNone = false;
        for (var i = 0; i < types.length; i++) if (types[i] === 1) hasNone = true;
        if (!hasNone) { fail('服务器不支持 None 认证'); return; }
        send([1]);
        state = 'auth';
      } else if (state === 'auth') {
        if (buffer.length < 4) return;
        var result = u32(take(4), 0);
        if (result !== 0) {
          if (buffer.length < 4) return;
          var rl = u32(buffer, 0);
          take(4);
          if (buffer.length < rl) return;
          fail(new TextDecoder().decode(take(rl)));
          return;
        }
        state = 'init';
      } else if (state === 'init') {
        if (buffer.length < 24) return;
        if (!handleServerInit()) return;
      } else if (state === 'normal') {
        if (!buffer.length) return;
        var type = buffer[0];
        if (type === 0) {
          if (buffer.length < 4) return;
          take(1);
          take(1);
          rectsLeft = u16(buffer, 0);
          take(2);
          state = 'rects';
        } else if (type === 1) {
          if (buffer.length < 4) return;
          var entries = u16(buffer, 2);
          take(4);
          if (buffer.length < entries * 6) return;
          take(entries * 6);
        } else if (type === 2) {
          take(1);
        } else if (type === 3) {
          if (buffer.length < 8) return;
          take(1);
          take(3);
          var length = u32(buffer, 0);
          take(4);
          if (buffer.length < length) return;
          take(length);
        } else {
          fail('未知消息 ' + type);
          return;
        }
      } else if (state === 'rects') {
        if (!parseRect()) return;
        rectsLeft--;
        if (rectsLeft <= 0) {
          state = 'normal';
          requestUpdate(true);
          if (!ready) {
            ready = true;
            notify('ready');
          }
        }
      } else {
        return;
      }
    }
  }

  ws = new WebSocket('ws://127.0.0.1:' + port);
  ws.binaryType = 'arraybuffer';
  ws.onopen = function () { setStatus('桥接已连接'); };
  ws.onerror = function () { fail('WebSocket 桥接失败'); };
  ws.onclose = function () { if (state !== 'failed') setStatus('已断开'); };
  ws.onmessage = function (event) {
    append(new Uint8Array(event.data));
    pump();
  };

  // ---- input ----
  function position(event) {
    var rect = canvas.getBoundingClientRect();
    var x = Math.round((event.clientX - rect.left) / rect.width * width);
    var y = Math.round((event.clientY - rect.top) / rect.height * height);
    return [Math.max(0, Math.min(width - 1, x)), Math.max(0, Math.min(height - 1, y))];
  }

  var pressed = 0;
  canvas.addEventListener('mousedown', function (e) {
    var p = position(e);
    pressed = e.button === 2 ? 4 : (e.button === 1 ? 2 : 1);
    sendPointer(p[0], p[1], pressed);
    if (e.button === 2) { sendPointer(p[0], p[1], 0); pressed = 0; }
    keys.focus();
    e.preventDefault();
  });
  canvas.addEventListener('mousemove', function (e) {
    if (!pressed) return;
    var p = position(e);
    sendPointer(p[0], p[1], pressed);
  });
  canvas.addEventListener('mouseup', function (e) {
    var p = position(e);
    sendPointer(p[0], p[1], 0);
    pressed = 0;
  });
  canvas.addEventListener('wheel', function (e) {
    var p = position(e);
    sendPointer(p[0], p[1], e.deltaY < 0 ? 8 : 16);
    sendPointer(p[0], p[1], 0);
    e.preventDefault();
  }, { passive: false });

  // Touch: one finger is the left button, two fingers scroll.
  var lastTouch = null;
  canvas.addEventListener('touchstart', function (e) {
    var t = e.touches[0];
    lastTouch = t ? [t.clientX, t.clientY] : null;
    if (e.touches.length === 1 && t) {
      var p = position(t);
      sendPointer(p[0], p[1], 1);
    }
    e.preventDefault();
  }, { passive: false });
  canvas.addEventListener('touchmove', function (e) {
    if (e.touches.length === 2 && lastTouch) {
      var t2 = e.touches[0];
      var p2 = position(t2);
      var dy = t2.clientY - lastTouch[1];
      if (Math.abs(dy) > 8) {
        sendPointer(p2[0], p2[1], dy > 0 ? 16 : 8);
        sendPointer(p2[0], p2[1], 0);
        lastTouch = [t2.clientX, t2.clientY];
      }
    } else if (e.touches.length === 1) {
      var t = e.touches[0];
      var p = position(t);
      sendPointer(p[0], p[1], 1);
      lastTouch = [t.clientX, t.clientY];
    }
    e.preventDefault();
  }, { passive: false });
  canvas.addEventListener('touchend', function (e) {
    if (lastTouch) {
      var p = position({ clientX: lastTouch[0], clientY: lastTouch[1] });
      sendPointer(p[0], p[1], 0);
    }
    lastTouch = null;
    e.preventDefault();
  }, { passive: false });

  var special = {
    Backspace: 0xff08, Tab: 0xff09, Enter: 0xff0d, Escape: 0xff1b,
    ArrowLeft: 0xff51, ArrowUp: 0xff52, ArrowRight: 0xff53, ArrowDown: 0xff54,
    Home: 0xff50, End: 0xff57, PageUp: 0xff55, PageDown: 0xff56,
    Delete: 0xffff, Shift: 0xffe1, Control: 0xffe3, Alt: 0xffe9, Meta: 0xffeb
  };
  function keySym(e) {
    if (special[e.key]) return special[e.key];
    if (e.key.length === 1) return e.key.charCodeAt(0);
    return 0;
  }
  keys.addEventListener('keydown', function (e) {
    var k = keySym(e);
    if (k) { sendKey(k, true); e.preventDefault(); }
  });
  keys.addEventListener('keyup', function (e) {
    var k = keySym(e);
    if (k) { sendKey(k, false); e.preventDefault(); }
  });
})();
