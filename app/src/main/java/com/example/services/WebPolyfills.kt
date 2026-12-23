package com.example.services

/**
 * Lightweight WebView JS polyfills for:
 * 1. Website Notifications (window.Notification API bridged to Android NotificationManager)
 * 2. HTML5 Media Playback tracking (video/audio play/pause/ended bridged to Android Media notification)
 */
object WebPolyfills {

    const val NOTIFICATION_JS_INTERFACE = "HeliumNotifyBridge"
    const val MEDIA_JS_INTERFACE = "HeliumMediaBridge"

    val NOTIFICATION_POLYFILL_SCRIPT: String = """
        (function(){
          if (window.__heliumNotifyInstalled) return;
          if (typeof window.isSecureContext === 'boolean' && !window.isSecureContext) return;
          window.__heliumNotifyInstalled = true;

          var pendingCallbacks = {};
          var nextReqId = 1;

          window.__heliumResolveNotifyPerm = function(reqId, state) {
            try {
              HeliumNotification.permission = state;
            } catch(e) {}
            var cb = pendingCallbacks[reqId];
            if (cb) {
              delete pendingCallbacks[reqId];
              cb(state);
            }
          };

          function HeliumNotification(title, options) {
            options = options || {};
            this.title = String(title || '');
            this.body = String(options.body || '');
            this.icon = String(options.icon || '');
            this.tag = String(options.tag || '');
            this.onclick = null;
            this.onclose = null;
            this.onerror = null;
            try {
              if (window.$NOTIFICATION_JS_INTERFACE) {
                window.$NOTIFICATION_JS_INTERFACE.showNotification(
                  location.origin || '',
                  this.title,
                  this.body,
                  location.href || ''
                );
              }
            } catch(e) {}
          }
          HeliumNotification.prototype.close = function() {
            if (typeof this.onclose === 'function') this.onclose();
          };
          HeliumNotification.prototype.addEventListener = function() {};
          HeliumNotification.prototype.removeEventListener = function() {};

          HeliumNotification.permission = 'default';
          try {
            if (window.$NOTIFICATION_JS_INTERFACE && window.$NOTIFICATION_JS_INTERFACE.getPermission) {
              HeliumNotification.permission = String(window.$NOTIFICATION_JS_INTERFACE.getPermission(location.origin || '') || 'default');
            }
          } catch(e) {}

          HeliumNotification.requestPermission = function(callback) {
            return new Promise(function(resolve) {
              var done = function(state) {
                try { if (typeof callback === 'function') callback(state); } catch(e) {}
                resolve(state);
              };
              if (!window.$NOTIFICATION_JS_INTERFACE || !window.$NOTIFICATION_JS_INTERFACE.requestPermission) {
                done('denied');
                return;
              }
              var reqId = String(nextReqId++);
              pendingCallbacks[reqId] = done;
              try {
                window.$NOTIFICATION_JS_INTERFACE.requestPermission(location.origin || '', reqId);
              } catch(e) {
                delete pendingCallbacks[reqId];
                done('denied');
              }
            });
          };

          window.Notification = HeliumNotification;
        })();
    """.trimIndent()

    val MEDIA_TRACKER_SCRIPT: String = """
        (function(){
          if (window.__heliumMediaTracked) return;
          window.__heliumMediaTracked = true;

          var mediaHandlers = {};
          var lastReportedPos = -1;
          var lastReportedDur = -1;
          var lastReportedPlaying = null;
          var lastReportedTitle = '';
          var lastReportedArtist = '';
          var lastReportedAlbum = '';
          var lastReportedArtKey = '';
          var lastSyncTime = 0;

          function getActiveMediaEl() {
            var el = window.__heliumLastMediaEl;
            if (el && el.isConnected !== false) return el;
            var all = document.querySelectorAll('video, audio');
            for (var i = 0; i < all.length; i++) {
              if (!all[i].paused && !all[i].ended) {
                window.__heliumLastMediaEl = all[i];
                return all[i];
              }
            }
            if (all.length > 0) {
              window.__heliumLastMediaEl = all[0];
              return all[0];
            }
            return null;
          }

          function resolveUrl(raw) {
            if (!raw) return '';
            try {
              var s = String(raw).trim();
              if (!s) return '';
              if (s.indexOf('data:image/') === 0) return s;
              if (s.indexOf('blob:') === 0) return '';
              return new URL(s, location.href).href;
            } catch(e) {
              return '';
            }
          }

          function getSortedArtworkCandidates(artworkList) {
            if (!artworkList || !artworkList.length) return [];
            var scored = [];
            for (var i = 0; i < artworkList.length; i++) {
              var item = artworkList[i];
              if (!item || !item.src) continue;
              var resolved = resolveUrl(item.src);
              if (!resolved) continue;
              var sizes = String(item.sizes || '');
              var score = 200;
              var m = sizes.match(/(\d+)\s*x\s*(\d+)/i);
              if (m) {
                var w = parseInt(m[1], 10) || 0;
                if (w >= 300 && w <= 800) score = 1000 + w;
                else if (w > 800) score = 950;
                else if (w > 0) score = w;
              }
              scored.push({ url: resolved, score: score });
            }
            scored.sort(function(a, b) { return b.score - a.score; });
            var out = [];
            for (var j = 0; j < scored.length; j++) {
              if (out.indexOf(scored[j].url) === -1) out.push(scored[j].url);
              if (out.length >= 4) break;
            }
            return out;
          }

          function getYoutubeThumbnail() {
            try {
              var host = (location.hostname || '').toLowerCase();
              if (host.indexOf('youtube.com') === -1 && host.indexOf('youtu.be') === -1) return '';
              var vid = '';
              if (host.indexOf('youtu.be') !== -1) {
                vid = (location.pathname || '').replace(/^\//, '').split('/')[0];
              } else {
                var sp = new URLSearchParams(location.search || '');
                vid = sp.get('v') || '';
                if (!vid) {
                  var sm = (location.pathname || '').match(/^\/(?:shorts|live|embed)\/([^\/?#]+)/);
                  if (sm) vid = sm[1];
                }
              }
              if (vid && /^[A-Za-z0-9_-]{6,20}$/.test(vid)) {
                return 'https://i.ytimg.com/vi/' + vid + '/hqdefault.jpg';
              }
            } catch(e) {}
            return '';
          }

          function getOgArtwork() {
            try {
              var og = document.querySelector('meta[property="og:image"], meta[name="twitter:image"], link[rel="image_src"]');
              if (og) {
                var v = og.getAttribute('content') || og.getAttribute('href') || '';
                return resolveUrl(v);
              }
            } catch(e) {}
            return '';
          }

          function getMediaInfo() {
            var meta = null;
            try { meta = navigator.mediaSession && navigator.mediaSession.metadata; } catch(e) {}
            var title = (meta && meta.title) ? String(meta.title).trim() : '';
            var artist = (meta && meta.artist) ? String(meta.artist).trim() : '';
            var album = (meta && meta.album) ? String(meta.album).trim() : '';
            var artworks = (meta && meta.artwork) ? getSortedArtworkCandidates(meta.artwork) : [];

            var el = getActiveMediaEl();
            if (el && el.poster) {
              var posterUrl = resolveUrl(el.poster);
              if (posterUrl && artworks.indexOf(posterUrl) === -1) artworks.push(posterUrl);
            }
            var ytThumb = getYoutubeThumbnail();
            if (ytThumb && artworks.indexOf(ytThumb) === -1) artworks.push(ytThumb);
            var ogArt = getOgArtwork();
            if (ogArt && artworks.indexOf(ogArt) === -1) artworks.push(ogArt);

            if (!title) {
              title = document.title || location.hostname || 'Media';
            }
            if (!artist) {
              try {
                var ytChannel = document.querySelector('#channel-name a, .slim-owner-channel-name, ytm-slim-owner-renderer .subhead, .ytm-media-item-byline');
                if (ytChannel && ytChannel.textContent) artist = ytChannel.textContent.trim();
              } catch(e) {}
            }
            var cleanHost = (location.hostname || '').replace(/^www\./i, '').replace(/^m\./i, '');
            if (!artist) artist = cleanHost;
            if (!album) album = cleanHost;
            return {
              title: title,
              artist: artist,
              album: album,
              artworks: artworks.slice(0, 6)
            };
          }

          function getTiming(el) {
            var dur = -1;
            var pos = 0;
            var rate = 1;
            if (el) {
              try {
                if (typeof el.duration === 'number' && isFinite(el.duration) && el.duration > 0) {
                  dur = Math.round(el.duration * 1000);
                }
                if (typeof el.currentTime === 'number' && isFinite(el.currentTime) && el.currentTime >= 0) {
                  pos = Math.round(el.currentTime * 1000);
                }
                if (typeof el.playbackRate === 'number' && isFinite(el.playbackRate) && el.playbackRate > 0) {
                  rate = el.playbackRate;
                }
              } catch(e) {}
            }
            return { dur: dur, pos: pos, rate: rate };
          }

          function notifyState(isPlaying, force) {
            try {
              if (!window.$MEDIA_JS_INTERFACE) return;
              var el = getActiveMediaEl();
              var info = getMediaInfo();
              var timing = getTiming(el);
              var artKey = info.artworks.join('|');
              var now = Date.now();
              if (!force &&
                  isPlaying === lastReportedPlaying &&
                  info.title === lastReportedTitle &&
                  info.artist === lastReportedArtist &&
                  info.album === lastReportedAlbum &&
                  artKey === lastReportedArtKey &&
                  timing.dur === lastReportedDur &&
                  Math.abs(timing.pos - lastReportedPos) < 1800 &&
                  now - lastSyncTime < 2200) {
                return;
              }
              lastReportedPlaying = isPlaying;
              lastReportedTitle = info.title;
              lastReportedArtist = info.artist;
              lastReportedAlbum = info.album;
              lastReportedArtKey = artKey;
              lastReportedDur = timing.dur;
              lastReportedPos = timing.pos;
              lastSyncTime = now;

              if (window.$MEDIA_JS_INTERFACE.onMediaMetadataJson) {
                window.$MEDIA_JS_INTERFACE.onMediaMetadataJson(
                  String(info.title || ''),
                  String(info.artist || ''),
                  String(info.album || ''),
                  JSON.stringify(info.artworks),
                  Boolean(isPlaying),
                  timing.dur,
                  timing.pos,
                  timing.rate
                );
              } else if (window.$MEDIA_JS_INTERFACE.onMediaMetadataChanged) {
                window.$MEDIA_JS_INTERFACE.onMediaMetadataChanged(
                  String(info.title || ''),
                  String(info.artist || ''),
                  String(info.album || ''),
                  String(info.artworks[0] || ''),
                  Boolean(isPlaying),
                  timing.dur,
                  timing.pos,
                  timing.rate
                );
              } else {
                window.$MEDIA_JS_INTERFACE.onMediaStateChanged(
                  String(info.title || ''),
                  String(info.artist || ''),
                  Boolean(isPlaying)
                );
              }
            } catch(e) {}
          }

          // Hook navigator.mediaSession action handlers so native prev/next/seek buttons work seamlessly
          try {
            if (navigator.mediaSession && typeof navigator.mediaSession.setActionHandler === 'function') {
              var origSetHandler = navigator.mediaSession.setActionHandler.bind(navigator.mediaSession);
              navigator.mediaSession.setActionHandler = function(action, handler) {
                mediaHandlers[action] = handler || null;
                return origSetHandler(action, handler);
              };
            }
          } catch(e) {}

          // Observe metadata updates from SPAs (YouTube, YouTube Music, Spotify, SoundCloud, etc.)
          try {
            if (navigator.mediaSession && typeof MediaSession === 'function') {
              var origMetaDesc = Object.getOwnPropertyDescriptor(MediaSession.prototype, 'metadata');
              if (origMetaDesc && origMetaDesc.set && origMetaDesc.get) {
                Object.defineProperty(navigator.mediaSession, 'metadata', {
                  configurable: true,
                  get: function() { return origMetaDesc.get.call(this); },
                  set: function(val) {
                    origMetaDesc.set.call(this, val);
                    setTimeout(function() {
                      var el = getActiveMediaEl();
                      if (el) notifyState(!el.paused && !el.ended, true);
                    }, 80);
                  }
                });
              }
            }
          } catch(e) {}

          function isMediaEl(t) {
            return t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO');
          }

          document.addEventListener('play', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t)) {
              window.__heliumLastMediaEl = t;
              notifyState(true, true);
              setTimeout(function() { if (!t.paused && !t.ended) notifyState(true, true); }, 450);
              setTimeout(function() { if (!t.paused && !t.ended) notifyState(true, true); }, 1300);
            }
          }, true);

          document.addEventListener('playing', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t)) {
              window.__heliumLastMediaEl = t;
              notifyState(true, true);
            }
          }, true);

          document.addEventListener('loadedmetadata', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t) && !t.paused) {
              window.__heliumLastMediaEl = t;
              notifyState(true, true);
            }
          }, true);

          document.addEventListener('durationchange', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t) && t === window.__heliumLastMediaEl) {
              notifyState(!t.paused && !t.ended, true);
            }
          }, true);

          document.addEventListener('seeked', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t) && t === window.__heliumLastMediaEl) {
              notifyState(!t.paused && !t.ended, true);
            }
          }, true);

          document.addEventListener('ratechange', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t) && t === window.__heliumLastMediaEl) {
              notifyState(!t.paused && !t.ended, true);
            }
          }, true);

          document.addEventListener('timeupdate', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t) && !t.paused && !t.ended && t === window.__heliumLastMediaEl) {
              notifyState(true, false);
            }
          }, true);

          function checkAnyPlayingAndNotify() {
            setTimeout(function() {
              var all = document.querySelectorAll('video, audio');
              var anyPlaying = false;
              for (var i = 0; i < all.length; i++) {
                if (!all[i].paused && !all[i].ended) anyPlaying = true;
              }
              if (!anyPlaying) notifyState(false, true);
            }, 120);
          }

          document.addEventListener('pause', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t)) checkAnyPlayingAndNotify();
          }, true);

          document.addEventListener('ended', function(ev) {
            var t = ev && ev.target;
            if (isMediaEl(t)) checkAnyPlayingAndNotify();
          }, true);

          function invokeMediaHandler(action, details) {
            var fn = mediaHandlers[action];
            if (typeof fn === 'function') {
              try { fn(details || { action: action }); return true; } catch(e) {}
            }
            return false;
          }

          window.__heliumMediaPlay = function() {
            if (invokeMediaHandler('play')) return;
            var el = getActiveMediaEl();
            if (!el) return;
            try {
              var p = el.play();
              if (p && typeof p.catch === 'function') p.catch(function(){});
            } catch(e) {}
          };

          window.__heliumMediaPause = function() {
            if (invokeMediaHandler('pause')) return;
            var el = getActiveMediaEl();
            if (el) el.pause();
          };

          window.__heliumMediaToggle = function() {
            var el = getActiveMediaEl();
            if (!el) return;
            if (el.paused) window.__heliumMediaPlay();
            else window.__heliumMediaPause();
          };

          window.__heliumMediaNext = function() {
            if (invokeMediaHandler('nexttrack')) return;
            var el = getActiveMediaEl();
            if (el && isFinite(el.currentTime)) {
              var target = el.currentTime + 10;
              el.currentTime = (isFinite(el.duration) && el.duration > 0) ? Math.min(el.duration, target) : target;
              notifyState(!el.paused && !el.ended, true);
            }
          };

          window.__heliumMediaPrev = function() {
            if (invokeMediaHandler('previoustrack')) return;
            var el = getActiveMediaEl();
            if (el && isFinite(el.currentTime)) {
              el.currentTime = Math.max(0, el.currentTime - 10);
              notifyState(!el.paused && !el.ended, true);
            }
          };

          window.__heliumMediaSeekTo = function(posMs) {
            var sec = Math.max(0, (Number(posMs) || 0) / 1000);
            if (invokeMediaHandler('seekto', { action: 'seekto', seekTime: sec })) {
              setTimeout(function() {
                var el = getActiveMediaEl();
                if (el) notifyState(!el.paused && !el.ended, true);
              }, 100);
              return;
            }
            var el = getActiveMediaEl();
            if (el) {
              try {
                el.currentTime = (isFinite(el.duration) && el.duration > 0) ? Math.min(el.duration, sec) : sec;
                notifyState(!el.paused && !el.ended, true);
              } catch(e) {}
            }
          };

          window.__heliumMediaStop = function() {
            var all = document.querySelectorAll('video, audio');
            for (var i = 0; i < all.length; i++) {
              try { all[i].pause(); } catch(e) {}
            }
            notifyState(false, true);
          };
        })();
    """.trimIndent()
}
