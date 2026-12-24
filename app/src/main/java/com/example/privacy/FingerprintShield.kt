package com.example.privacy

import com.example.adblock.LanGuard
import java.security.SecureRandom
import java.util.Locale

/**
 * Desktop Helium-style per-session, per-origin fingerprinting randomization.
 *
 * Uses a fast deterministic PRNG (mulberry32) seeded by `(sessionSeed ^ originHash)` so:
 * - Trackers see a completely different fingerprint on every site and every new app session.
 * - Within the same site and session, values stay consistent to avoid rendering glitches.
 * - Visual appearance, audio playback, logins, and CAPTCHAs remain unaffected.
 */
class FingerprintShield {

    private val random = SecureRandom()

    @Volatile
    var sessionSeed: Int = generateSeed()
        private set

    fun rotateSeed(): Int {
        val next = generateSeed()
        sessionSeed = next
        return next
    }

    private fun generateSeed(): Int {
        // Keep strictly positive 31-bit non-zero integer for JS bitwise safety
        return (random.nextInt(0x7FFF_FFFE) + 1)
    }

    /**
     * Generates a self-contained document_start JavaScript payload.
     *
     * @param seedOverride Optional seed (e.g. fresh ephemeral seed for Incognito tabs).
     * @param isDesktopMode Aligns normalized platform/touch values with the active User-Agent.
     * @param disabledHosts Lowercase normalized hosts where the user turned off the Helium Shield.
     * @param bypassHosts Auth/CAPTCHA hosts excluded from Canvas/DOMRect perturbation.
     */
    fun buildScript(
        seedOverride: Int? = null,
        isDesktopMode: Boolean = false,
        disabledHosts: Set<String> = emptySet(),
        bypassHosts: Set<String> = emptySet()
    ): String {
        val seed = seedOverride ?: sessionSeed
        val disabledJson = toJsStringArray(disabledHosts)
        val bypassJson = toJsStringArray(bypassHosts)
        val platformValue = if (isDesktopMode) "Linux x86_64" else "Linux armv8l"
        val touchPoints = if (isDesktopMode) 0 else 5

        return """
            (function(){
              'use strict';
              try {
                if (window.__heliumFpInstalled) return;
                window.__heliumFpInstalled = true;

                var host = '';
                try { host = (location.hostname || '').toLowerCase().replace(/^www\./, ''); } catch(e) {}
                if (!host) return;

                var DISABLED = $disabledJson;
                var BYPASS = $bypassJson;

                function matchesHostList(h, list) {
                  for (var i = 0; i < list.length; i++) {
                    var item = list[i];
                    if (h === item || h.endsWith('.' + item)) return true;
                  }
                  return false;
                }

                // Respect per-site Helium Shield toggle
                if (matchesHostList(host, DISABLED)) return;

                // Always expose privacy preference signals (DNT + Global Privacy Control)
                try {
                  Object.defineProperty(navigator, 'doNotTrack', { get: function(){ return '1'; }, configurable: true });
                } catch(e) {}
                try {
                  Object.defineProperty(navigator, 'globalPrivacyControl', { get: function(){ return true; }, configurable: true });
                } catch(e) {}

                // Skip aggressive noise on OAuth / CAPTCHA / identity origins so logins always succeed
                if (matchesHostList(host, BYPASS)) return;

                // Keep native-looking Function.prototype.toString for wrapped APIs
                var cloaked = typeof WeakMap === 'function' ? new WeakMap() : null;
                var origFnToString = Function.prototype.toString;
                if (cloaked) {
                  try {
                    var patchedToString = function toString() {
                      if (cloaked.has(this)) return cloaked.get(this);
                      return origFnToString.call(this);
                    };
                    cloaked.set(patchedToString, 'function toString() { [native code] }');
                    Object.defineProperty(Function.prototype, 'toString', {
                      value: patchedToString,
                      configurable: true,
                      writable: true
                    });
                  } catch(e) {}
                }
                function cloak(fn, orig) {
                  if (cloaked && typeof fn === 'function') {
                    try {
                      var name = (orig && orig.name) ? orig.name : (fn.name || '');
                      cloaked.set(fn, 'function ' + name + '() { [native code] }');
                    } catch(e) {}
                  }
                  return fn;
                }

                // FNV-1a hash of hostname combined with rotating session seed
                var hHash = 2166136261 >>> 0;
                for (var hi = 0; hi < host.length; hi++) {
                  hHash ^= host.charCodeAt(hi);
                  hHash = Math.imul(hHash, 16777619) >>> 0;
                }
                var SEED = (($seed >>> 0) ^ hHash) >>> 0;
                if (SEED === 0) SEED = 0x9e3779b9;

                function mulberry32(a) {
                  var t = a >>> 0;
                  return function() {
                    t = (t + 0x6D2B79F5) >>> 0;
                    var r = Math.imul(t ^ (t >>> 15), 1 | t);
                    r = (r + Math.imul(r ^ (r >>> 7), 61 | r)) ^ r;
                    return ((r ^ (r >>> 14)) >>> 0) / 4294967296;
                  };
                }
                var prng = mulberry32(SEED);
                var noiseR = ((prng() * 2) | 0) * 2 - 1; // -1 or +1
                var noiseG = ((prng() * 2) | 0) * 2 - 1;
                var noiseB = ((prng() * 2) | 0) * 2 - 1;
                var stride = 7 + ((prng() * 19) | 0);
                var rectJitter = (prng() - 0.5) * 0.0004;
                var textJitter = (prng() - 0.5) * 0.0002;
                var audioNoiseAmp = (prng() * 0.8 + 0.2) * 1e-7;

                // Helper: detect private/local origin (skip WebRTC candidate stripping on LAN pages)
                var isLocalOrigin = (
                  host === 'localhost' ||
                  host.endsWith('.localhost') ||
                  host.endsWith('.local') ||
                  /^127\./.test(host) ||
                  /^10\./.test(host) ||
                  /^192\.168\./.test(host) ||
                  /^172\.(1[6-9]|2\d|3[0-1])\./.test(host)
                );

                // 1. Canvas 2D pixel noise (deterministic per session+origin, never modifies on-screen canvas)
                function applyPixelNoise(data, w, h) {
                  if (!data || !data.length || w <= 0 || h <= 0) return;
                  var total = data.length;
                  var step = Math.max(4, (stride * 4));
                  var offset = (SEED % Math.max(1, stride)) * 4;
                  var maxChanges = 160;
                  var changed = 0;
                  for (var i = offset; i + 3 < total && changed < maxChanges; i += step) {
                    if (data[i + 3] === 0) continue; // preserve fully transparent pixels
                    var r = data[i] + noiseR;
                    var g = data[i + 1] + noiseG;
                    var b = data[i + 2] + noiseB;
                    data[i] = r < 0 ? 0 : (r > 255 ? 255 : r);
                    data[i + 1] = g < 0 ? 0 : (g > 255 ? 255 : g);
                    data[i + 2] = b < 0 ? 0 : (b > 255 ? 255 : b);
                    changed++;
                  }
                  if (changed === 0) {
                    for (var j = 0; j + 3 < total && changed < 16; j += 4) {
                      if (data[j + 3] === 0) continue;
                      var r2 = data[j] + noiseR;
                      var g2 = data[j + 1] + noiseG;
                      var b2 = data[j + 2] + noiseB;
                      data[j] = r2 < 0 ? 0 : (r2 > 255 ? 255 : r2);
                      data[j + 1] = g2 < 0 ? 0 : (g2 > 255 ? 255 : g2);
                      data[j + 2] = b2 < 0 ? 0 : (b2 > 255 ? 255 : b2);
                      changed++;
                    }
                  }
                }

                function makeNoisyClone(canvas) {
                  try {
                    var w = canvas.width || 0;
                    var h = canvas.height || 0;
                    if (w <= 0 || h <= 0 || w > 4096 || h > 4096) return null;
                    var copy = document.createElement('canvas');
                    copy.width = w;
                    copy.height = h;
                    var ctx = copy.getContext('2d');
                    if (!ctx) return null;
                    ctx.drawImage(canvas, 0, 0);
                    var imgData = origGetImageData.call(ctx, 0, 0, w, h);
                    applyPixelNoise(imgData.data, w, h);
                    ctx.putImageData(imgData, 0, 0);
                    return copy;
                  } catch(e) {
                    return null;
                  }
                }

                if (typeof CanvasRenderingContext2D !== 'undefined' && CanvasRenderingContext2D.prototype.getImageData) {
                  var origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
                  var wrappedGetImageData = function getImageData(sx, sy, sw, sh) {
                    var res = origGetImageData.apply(this, arguments);
                    try {
                      if (res && res.data) applyPixelNoise(res.data, res.width, res.height);
                    } catch(e) {}
                    return res;
                  };
                  Object.defineProperty(CanvasRenderingContext2D.prototype, 'getImageData', {
                    value: cloak(wrappedGetImageData, origGetImageData),
                    configurable: true,
                    writable: true
                  });

                  var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
                  var wrappedToDataURL = function toDataURL() {
                    var copy = makeNoisyClone(this);
                    return origToDataURL.apply(copy || this, arguments);
                  };
                  Object.defineProperty(HTMLCanvasElement.prototype, 'toDataURL', {
                    value: cloak(wrappedToDataURL, origToDataURL),
                    configurable: true,
                    writable: true
                  });

                  if (typeof HTMLCanvasElement.prototype.toBlob === 'function') {
                    var origToBlob = HTMLCanvasElement.prototype.toBlob;
                    var wrappedToBlob = function toBlob() {
                      var copy = makeNoisyClone(this);
                      return origToBlob.apply(copy || this, arguments);
                    };
                    Object.defineProperty(HTMLCanvasElement.prototype, 'toBlob', {
                      value: cloak(wrappedToBlob, origToBlob),
                      configurable: true,
                      writable: true
                    });
                  }

                  // Subtle measureText jitter (resists font-metric canvas fingerprinting)
                  if (typeof CanvasRenderingContext2D.prototype.measureText === 'function') {
                    var origMeasureText = CanvasRenderingContext2D.prototype.measureText;
                    var wrappedMeasureText = function measureText(txt) {
                      var m = origMeasureText.apply(this, arguments);
                      try {
                        if (m && typeof m.width === 'number' && m.width > 0) {
                          Object.defineProperty(m, 'width', {
                            value: m.width + textJitter,
                            configurable: true
                          });
                        }
                      } catch(e) {}
                      return m;
                    };
                    Object.defineProperty(CanvasRenderingContext2D.prototype, 'measureText', {
                      value: cloak(wrappedMeasureText, origMeasureText),
                      configurable: true,
                      writable: true
                    });
                  }
                }

                // OffscreenCanvas 2D readback protection
                if (typeof OffscreenCanvasRenderingContext2D !== 'undefined' && OffscreenCanvasRenderingContext2D.prototype.getImageData) {
                  var origOffGetImageData = OffscreenCanvasRenderingContext2D.prototype.getImageData;
                  var wrappedOffGetImageData = function getImageData(sx, sy, sw, sh) {
                    var res = origOffGetImageData.apply(this, arguments);
                    try {
                      if (res && res.data) applyPixelNoise(res.data, res.width, res.height);
                    } catch(e) {}
                    return res;
                  };
                  Object.defineProperty(OffscreenCanvasRenderingContext2D.prototype, 'getImageData', {
                    value: cloak(wrappedOffGetImageData, origOffGetImageData),
                    configurable: true,
                    writable: true
                  });
                }
                if (typeof OffscreenCanvas !== 'undefined' && OffscreenCanvas.prototype.convertToBlob) {
                  var origConvertToBlob = OffscreenCanvas.prototype.convertToBlob;
                  var wrappedConvertToBlob = function convertToBlob(opts) {
                    try {
                      var w = this.width || 0;
                      var h = this.height || 0;
                      if (w > 0 && h > 0 && w <= 4096 && h <= 4096) {
                        var offCopy = new OffscreenCanvas(w, h);
                        var oCtx = offCopy.getContext('2d');
                        if (oCtx && typeof OffscreenCanvasRenderingContext2D !== 'undefined') {
                          oCtx.drawImage(this, 0, 0);
                          var oImg = origOffGetImageData ? origOffGetImageData.call(oCtx, 0, 0, w, h) : oCtx.getImageData(0, 0, w, h);
                          applyPixelNoise(oImg.data, w, h);
                          oCtx.putImageData(oImg, 0, 0);
                          return origConvertToBlob.apply(offCopy, arguments);
                        }
                      }
                    } catch(e) {}
                    return origConvertToBlob.apply(this, arguments);
                  };
                  Object.defineProperty(OffscreenCanvas.prototype, 'convertToBlob', {
                    value: cloak(wrappedConvertToBlob, origConvertToBlob),
                    configurable: true,
                    writable: true
                  });
                }

                // 2. WebGL & WebGL2 GPU vendor/renderer randomization + readPixels noise
                var GPU_PROFILES = [
                  ['Qualcomm', 'Adreno (TM) 650'],
                  ['Qualcomm', 'Adreno (TM) 730'],
                  ['Qualcomm', 'Adreno (TM) 642L'],
                  ['ARM', 'Mali-G78'],
                  ['ARM', 'Mali-G710'],
                  ['ARM', 'Mali-G57 MC2'],
                  ['Google Inc. (Qualcomm)', 'ANGLE (Qualcomm, Adreno (TM) 660, OpenGL ES 3.2)'],
                  ['Google Inc. (ARM)', 'ANGLE (ARM, Mali-G77, OpenGL ES 3.2)']
                ];
                var gpuProfile = GPU_PROFILES[SEED % GPU_PROFILES.length];

                function patchWebGL(proto) {
                  if (!proto || !proto.getParameter) return;
                  var origGetParam = proto.getParameter;
                  var wrappedGetParam = function getParameter(p) {
                    // VENDOR (7936) / RENDERER (7937) / UNMASKED_VENDOR_WEBGL (37445) / UNMASKED_RENDERER_WEBGL (37446)
                    if (p === 7936 || p === 37445) return gpuProfile[0];
                    if (p === 7937 || p === 37446) return gpuProfile[1];
                    return origGetParam.apply(this, arguments);
                  };
                  Object.defineProperty(proto, 'getParameter', {
                    value: cloak(wrappedGetParam, origGetParam),
                    configurable: true,
                    writable: true
                  });

                  if (proto.readPixels) {
                    var origReadPixels = proto.readPixels;
                    var wrappedReadPixels = function readPixels(x, y, w, h, format, type, pixels) {
                      var res = origReadPixels.apply(this, arguments);
                      try {
                        if (pixels && pixels.length && type === 5121) { // UNSIGNED_BYTE
                          applyPixelNoise(pixels, w || 1, h || 1);
                        }
                      } catch(e) {}
                      return res;
                    };
                    Object.defineProperty(proto, 'readPixels', {
                      value: cloak(wrappedReadPixels, origReadPixels),
                      configurable: true,
                      writable: true
                    });
                  }
                }
                if (typeof WebGLRenderingContext !== 'undefined') patchWebGL(WebGLRenderingContext.prototype);
                if (typeof WebGL2RenderingContext !== 'undefined') patchWebGL(WebGL2RenderingContext.prototype);

                // 3. AudioContext fingerprinting resistance (deterministic sub-inaudible noise)
                if (typeof AudioBuffer !== 'undefined' && AudioBuffer.prototype.getChannelData) {
                  var origGetChannelData = AudioBuffer.prototype.getChannelData;
                  var audioPatched = typeof WeakSet === 'function' ? new WeakSet() : null;
                  var wrappedGetChannelData = function getChannelData() {
                    var buf = origGetChannelData.apply(this, arguments);
                    try {
                      if (buf && buf.length > 0 && (!audioPatched || !audioPatched.has(buf))) {
                        if (audioPatched) audioPatched.add(buf);
                        var step = Math.max(17, stride * 3);
                        for (var i = 0; i < buf.length; i += step) {
                          buf[i] = buf[i] + audioNoiseAmp * (((i / step) % 2 === 0) ? 1 : -1);
                        }
                      }
                    } catch(e) {}
                    return buf;
                  };
                  Object.defineProperty(AudioBuffer.prototype, 'getChannelData', {
                    value: cloak(wrappedGetChannelData, origGetChannelData),
                    configurable: true,
                    writable: true
                  });

                  if (typeof AudioBuffer.prototype.copyFromChannel === 'function') {
                    var origCopyFromChannel = AudioBuffer.prototype.copyFromChannel;
                    var wrappedCopyFromChannel = function copyFromChannel(dest, channelNumber, startInChannel) {
                      var res = origCopyFromChannel.apply(this, arguments);
                      try {
                        if (dest && dest.length > 0) {
                          var step = Math.max(17, stride * 3);
                          for (var i = 0; i < dest.length; i += step) {
                            dest[i] = dest[i] + audioNoiseAmp * (((i / step) % 2 === 0) ? 1 : -1);
                          }
                        }
                      } catch(e) {}
                      return res;
                    };
                    Object.defineProperty(AudioBuffer.prototype, 'copyFromChannel', {
                      value: cloak(wrappedCopyFromChannel, origCopyFromChannel),
                      configurable: true,
                      writable: true
                    });
                  }
                }

                if (typeof AnalyserNode !== 'undefined' && AnalyserNode.prototype.getFloatFrequencyData) {
                  var origGetFreq = AnalyserNode.prototype.getFloatFrequencyData;
                  var wrappedGetFreq = function getFloatFrequencyData(arr) {
                    var r = origGetFreq.apply(this, arguments);
                    try {
                      if (arr && arr.length > 0) {
                        for (var i = 0; i < arr.length; i += 13) {
                          arr[i] = arr[i] + audioNoiseAmp * 1000;
                        }
                      }
                    } catch(e) {}
                    return r;
                  };
                  Object.defineProperty(AnalyserNode.prototype, 'getFloatFrequencyData', {
                    value: cloak(wrappedGetFreq, origGetFreq),
                    configurable: true,
                    writable: true
                  });
                }

                // 4. Navigator hardware & surface normalization
                var CORE_CHOICES = [4, 6, 8];
                var MEM_CHOICES = [4, 8];
                var spoofCores = CORE_CHOICES[SEED % CORE_CHOICES.length];
                var spoofMem = MEM_CHOICES[(SEED >>> 3) % MEM_CHOICES.length];

                function defineNavProp(prop, val) {
                  try {
                    Object.defineProperty(navigator, prop, {
                      get: cloak(function() { return val; }, null),
                      configurable: true
                    });
                  } catch(e) {}
                }
                defineNavProp('hardwareConcurrency', spoofCores);
                defineNavProp('deviceMemory', spoofMem);
                defineNavProp('maxTouchPoints', $touchPoints);
                defineNavProp('platform', '$platformValue');

                // Collapse navigator.languages to single primary locale to cut entropy
                try {
                  var primaryLang = (navigator.language || 'en-US').split(',')[0] || 'en-US';
                  defineNavProp('languages', Object.freeze([primaryLang]));
                } catch(e) {}

                // Minimize high-entropy Client Hints (navigator.userAgentData)
                try {
                  if (navigator.userAgentData && typeof navigator.userAgentData.getHighEntropyValues === 'function') {
                    var uad = navigator.userAgentData;
                    var origHighEntropy = uad.getHighEntropyValues.bind(uad);
                    var wrappedHighEntropy = function getHighEntropyValues(hints) {
                      return origHighEntropy(hints).then(function(res) {
                        var copy = Object.assign({}, res);
                        if ('model' in copy) copy.model = '';
                        if ('platformVersion' in copy) copy.platformVersion = '';
                        if ('uaFullVersion' in copy) copy.uaFullVersion = '';
                        if ('bitness' in copy) copy.bitness = '';
                        if ('fullVersionList' in copy) copy.fullVersionList = [];
                        return copy;
                      });
                    };
                    Object.defineProperty(uad, 'getHighEntropyValues', {
                      value: cloak(wrappedHighEntropy, origHighEntropy),
                      configurable: true
                    });
                  }
                } catch(e) {}

                // Coarsen performance.now() to 0.1ms (100us) against timing fingerprinting
                try {
                  if (typeof performance !== 'undefined' && typeof performance.now === 'function') {
                    var origPerfNow = performance.now.bind(performance);
                    var wrappedPerfNow = function now() {
                      return Math.round(origPerfNow() * 10) / 10;
                    };
                    Object.defineProperty(performance, 'now', {
                      value: cloak(wrappedPerfNow, origPerfNow),
                      configurable: true,
                      writable: true
                    });
                  }
                } catch(e) {}

                // Normalize Network Information API
                try {
                  if (navigator.connection) {
                    var fakeConn = {
                      effectiveType: '4g',
                      type: 'wifi',
                      rtt: 50,
                      downlink: 10,
                      saveData: false,
                      addEventListener: function(){},
                      removeEventListener: function(){},
                      onchange: null
                    };
                    defineNavProp('connection', fakeConn);
                  }
                } catch(e) {}

                // Disable Battery Status API fingerprinting
                if (typeof navigator.getBattery === 'function') {
                  var fakeBattery = function getBattery() {
                    return Promise.reject(new DOMException('Battery Status API disabled', 'NotAllowedError'));
                  };
                  try {
                    Object.defineProperty(navigator, 'getBattery', {
                      value: cloak(fakeBattery, navigator.getBattery),
                      configurable: true
                    });
                  } catch(e) {}
                }

                // Normalize screen color depth
                try {
                  Object.defineProperty(screen, 'colorDepth', { get: function(){ return 24; }, configurable: true });
                  Object.defineProperty(screen, 'pixelDepth', { get: function(){ return 24; }, configurable: true });
                } catch(e) {}

                // 5. DOMRect / ClientRects sub-pixel jitter (skip YouTube player for 60fps layout stability)
                var isYouTubeHost = (
                  host === 'youtube.com' || host.endsWith('.youtube.com') ||
                  host === 'youtu.be' || host.endsWith('.youtube-nocookie.com')
                );
                if (!isYouTubeHost) {
                  function jitterRect(rect) {
                    if (!rect || typeof rect.width !== 'number') return rect;
                    try {
                      return new DOMRect(
                        rect.x + rectJitter,
                        rect.y + rectJitter,
                        rect.width + (rect.width > 0 ? rectJitter : 0),
                        rect.height + (rect.height > 0 ? rectJitter : 0)
                      );
                    } catch(e) {
                      return rect;
                    }
                  }

                  if (typeof Element !== 'undefined' && Element.prototype.getBoundingClientRect) {
                    var origGetBCR = Element.prototype.getBoundingClientRect;
                    var wrappedGetBCR = function getBoundingClientRect() {
                      return jitterRect(origGetBCR.apply(this, arguments));
                    };
                    Object.defineProperty(Element.prototype, 'getBoundingClientRect', {
                      value: cloak(wrappedGetBCR, origGetBCR),
                      configurable: true,
                      writable: true
                    });
                  }

                  if (typeof Element !== 'undefined' && Element.prototype.getClientRects) {
                    var origElRects = Element.prototype.getClientRects;
                    var wrappedElRects = function getClientRects() {
                      var list = origElRects.apply(this, arguments);
                      try {
                        if (!list || !list.length) return list;
                        var out = [];
                        for (var ri = 0; ri < list.length; ri++) out.push(jitterRect(list[ri]));
                        return out;
                      } catch(e) {
                        return list;
                      }
                    };
                    Object.defineProperty(Element.prototype, 'getClientRects', {
                      value: cloak(wrappedElRects, origElRects),
                      configurable: true,
                      writable: true
                    });
                  }

                  if (typeof Range !== 'undefined' && Range.prototype.getBoundingClientRect) {
                    var origRangeBCR = Range.prototype.getBoundingClientRect;
                    var wrappedRangeBCR = function getBoundingClientRect() {
                      return jitterRect(origRangeBCR.apply(this, arguments));
                    };
                    Object.defineProperty(Range.prototype, 'getBoundingClientRect', {
                      value: cloak(wrappedRangeBCR, origRangeBCR),
                      configurable: true,
                      writable: true
                    });
                  }

                  if (typeof Range !== 'undefined' && Range.prototype.getClientRects) {
                    var origRangeRects = Range.prototype.getClientRects;
                    var wrappedRangeRects = function getClientRects() {
                      var list = origRangeRects.apply(this, arguments);
                      try {
                        if (!list || !list.length) return list;
                        var out = [];
                        for (var rj = 0; rj < list.length; rj++) out.push(jitterRect(list[rj]));
                        return out;
                      } catch(e) {
                        return list;
                      }
                    };
                    Object.defineProperty(Range.prototype, 'getClientRects', {
                      value: cloak(wrappedRangeRects, origRangeRects),
                      configurable: true,
                      writable: true
                    });
                  }
                }

                // 6. WebRTC private/LAN IP candidate leak protection
                if (!isLocalOrigin) {
                  var privateIpRegex = /(?:^|\s)((?:10|127)\.\d{1,3}\.\d{1,3}\.\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|172\.(?:1[6-9]|2\d|3[0-1])\.\d{1,3}\.\d{1,3}|100\.(?:6[4-9]|[7-9]\d|1[0-1]\d|12[0-7])\.\d{1,3}\.\d{1,3}|169\.254\.\d{1,3}\.\d{1,3}|[a-f0-9-]+\.local|fe80:[a-f0-9:]*|f[cd][a-f0-9]{2}:[a-f0-9:]*)(?:\s|${'$'})/i;
                  var wrapRtc = function(name) {
                    var OrigRTC = window[name];
                    if (typeof OrigRTC !== 'function') return;
                    var PatchedRTC = function(config, constraints) {
                      var pc = new OrigRTC(config, constraints);
                      try {
                        var origAddEv = pc.addEventListener.bind(pc);
                        pc.addEventListener = function(type, listener, opts) {
                          if (type === 'icecandidate' && typeof listener === 'function') {
                            var safeListener = function(ev) {
                              if (ev && ev.candidate && ev.candidate.candidate && privateIpRegex.test(ev.candidate.candidate)) {
                                return;
                              }
                              return listener.call(this, ev);
                            };
                            return origAddEv(type, safeListener, opts);
                          }
                          return origAddEv(type, listener, opts);
                        };
                        var stripPrivateSdp = function(desc) {
                          if (!desc || !desc.sdp) return desc;
                          try {
                            var clean = String(desc.sdp).split('\n').filter(function(line) {
                              if (line.indexOf('a=candidate:') !== 0) return true;
                              return !privateIpRegex.test(line);
                            }).join('\n');
                            return { type: desc.type, sdp: clean };
                          } catch(e) {
                            return desc;
                          }
                        };
                        if (typeof pc.createOffer === 'function') {
                          var origOffer = pc.createOffer.bind(pc);
                          pc.createOffer = function() {
                            return origOffer.apply(pc, arguments).then(stripPrivateSdp);
                          };
                        }
                        if (typeof pc.createAnswer === 'function') {
                          var origAnswer = pc.createAnswer.bind(pc);
                          pc.createAnswer = function() {
                            return origAnswer.apply(pc, arguments).then(stripPrivateSdp);
                          };
                        }
                        var origOnIce = null;
                        Object.defineProperty(pc, 'onicecandidate', {
                          configurable: true,
                          get: function() { return origOnIce; },
                          set: function(fn) {
                            origOnIce = fn;
                            origAddEv('icecandidate', function(ev) {
                              if (typeof fn !== 'function') return;
                              if (ev && ev.candidate && ev.candidate.candidate && privateIpRegex.test(ev.candidate.candidate)) {
                                return;
                              }
                              fn.call(pc, ev);
                            });
                          }
                        });
                      } catch(e) {}
                      return pc;
                    };
                    PatchedRTC.prototype = OrigRTC.prototype;
                    window[name] = cloak(PatchedRTC, OrigRTC);
                  };
                  wrapRtc('RTCPeerConnection');
                  wrapRtc('webkitRTCPeerConnection');
                }
              } catch(e) {}
            })();
        """.trimIndent()
    }

    private fun toJsStringArray(hosts: Set<String>): String {
        if (hosts.isEmpty()) return "[]"
        val escaped = hosts.mapNotNull { raw ->
            val clean = raw.trim().lowercase(Locale.ROOT).removePrefix("www.")
            if (clean.isEmpty() || !clean.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) {
                null
            } else {
                "'$clean'"
            }
        }
        return "[${escaped.joinToString(",")}]"
    }

    fun isProtectedHost(url: String?, globalEnabled: Boolean, disabledHosts: Set<String>): Boolean {
        if (!globalEnabled || url.isNullOrBlank()) return false
        val host = LanGuard.extractHost(url)?.removePrefix("www.") ?: return false
        if (host.isEmpty()) return false
        return disabledHosts.none { host == it || host.endsWith(".$it") }
    }
}
