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
          window.__heliumNotifyInstalled = true;

          var pendingCallbacks = {};
          var nextReqId = 1;

          window.__heliumResolveNotifyPerm = function(reqId, state) {
            try {
              Notification.permission = state;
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

          function getMediaTitle() {
            try {
              if (navigator.mediaSession && navigator.mediaSession.metadata && navigator.mediaSession.metadata.title) {
                return navigator.mediaSession.metadata.title;
              }
            } catch(e) {}
            return document.title || location.hostname || 'Media';
          }

          function getMediaArtist() {
            try {
              if (navigator.mediaSession && navigator.mediaSession.metadata && navigator.mediaSession.metadata.artist) {
                return navigator.mediaSession.metadata.artist;
              }
            } catch(e) {}
            return location.hostname || '';
          }

          function notifyState(isPlaying) {
            try {
              if (window.$MEDIA_JS_INTERFACE) {
                window.$MEDIA_JS_INTERFACE.onMediaStateChanged(
                  getMediaTitle(),
                  getMediaArtist(),
                  Boolean(isPlaying)
                );
              }
            } catch(e) {}
          }

          document.addEventListener('play', function(ev) {
            var t = ev && ev.target;
            if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
              window.__heliumLastMediaEl = t;
              notifyState(true);
            }
          }, true);

          document.addEventListener('pause', function(ev) {
            var t = ev && ev.target;
            if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
              setTimeout(function() {
                var all = document.querySelectorAll('video, audio');
                var anyPlaying = false;
                for (var i = 0; i < all.length; i++) {
                  if (!all[i].paused && !all[i].ended) anyPlaying = true;
                }
                if (!anyPlaying) notifyState(false);
              }, 120);
            }
          }, true);

          document.addEventListener('ended', function(ev) {
            var t = ev && ev.target;
            if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
              notifyState(false);
            }
          }, true);

          window.__heliumMediaToggle = function() {
            var el = window.__heliumLastMediaEl || document.querySelector('video, audio');
            if (!el) return;
            if (el.paused) {
              el.play().catch(function(){});
            } else {
              el.pause();
            }
          };

          window.__heliumMediaStop = function() {
            var all = document.querySelectorAll('video, audio');
            for (var i = 0; i < all.length; i++) {
              try { all[i].pause(); } catch(e) {}
            }
            notifyState(false);
          };
        })();
    """.trimIndent()
}
