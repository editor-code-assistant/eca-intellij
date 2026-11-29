(ns dev.eca.eca-intellij.audio-recorder
  "Records the microphone in the JVM for voice dictation: the webview runs
   in JCEF from `http://eca`, which isn't a secure context, so it can't use
   getUserMedia and asks the plugin to record instead.

   One recording per key (the project). Each operation is split in a quick
   state change, done right away so recording messages apply in the order
   the webview sent them, and blocking work (opening, stopping the line)
   the caller runs on a worker thread:

     start:  `begin-start!` then `complete-start!`
     stop:   `detach!` then `finish!` (the recorded PCM)
     cancel: `detach!` then `finish!`, ignoring the PCM

   The javax.sound specifics live in `open-capture!`, which tests replace
   with a fake as CI may have no capture device. Never logs the audio."
  (:require
   [com.github.ericdallo.clj4intellij.logger :as logger])
  (:import
   [com.github.ericdallo.clj4intellij ClojureClassLoader]
   [java.io ByteArrayOutputStream]
   [java.nio ByteBuffer ByteOrder]
   [java.util Base64]
   [java.util.concurrent Executors Future ScheduledExecutorService ThreadFactory TimeUnit]
   [java.util.concurrent.atomic AtomicBoolean]
   [javax.sound.sampled AudioFormat AudioSystem DataLine$Info LineUnavailableException TargetDataLine]))

(set! *warn-on-reflection* true)

(def sample-rate 16000)
(def channels 1)
(def bits-per-sample 16)

(def max-recording-ms
  "Safety net: a recording stops on its own after this long, should the
   webview (which caps recordings at 5 min) never ask to stop it."
  (* 6 60 1000))

(defn ^:private audio-format ^AudioFormat []
  ;; 16 kHz, 16-bit, mono, signed, little-endian: the WAV every
  ;; transcription provider takes.
  (AudioFormat. (float sample-rate) (int bits-per-sample) (int channels) true false))

(defn ^:private recording-error [^String message]
  (ex-info message {::user-message message}))

(defn user-message
  "The sentence to show the user for a failure of this namespace, or nil."
  [e]
  (::user-message (ex-data e)))

(defn ^:private daemon-thread ^Thread [^Runnable f ^String name]
  (doto (Thread. f name)
    (.setDaemon true)
    (.setContextClassLoader (.getClassLoader ClojureClassLoader))))

(defn open-capture!
  "Starts recording the default microphone and returns a fn that stops it
   and returns the recorded PCM bytes (16 kHz mono 16-bit LE). Throws an
   ex-info carrying a `user-message` when the microphone can't be used.
   Blocking: opening the line can take a while (or wait on an OS prompt)."
  []
  (let [fmt (audio-format)
        info (DataLine$Info. TargetDataLine fmt)
        _ (when-not (AudioSystem/isLineSupported info)
            (throw (recording-error "No microphone was found.")))
        ^TargetDataLine line (try
                               (AudioSystem/getTargetDataLine fmt)
                               (catch IllegalArgumentException _
                                 (throw (recording-error "No microphone was found.")))
                               (catch SecurityException _
                                 (throw (recording-error "Microphone access was denied. Allow it in your system settings to dictate."))))
        _ (try
            (.open line fmt)
            (catch LineUnavailableException _
              (throw (recording-error "The microphone is unavailable, maybe in use by another app.")))
            (catch SecurityException _
              (throw (recording-error "Microphone access was denied. Allow it in your system settings to dictate."))))
        out (ByteArrayOutputStream.)
        running (AtomicBoolean. true)
        ;; ~100 ms of audio per read, a whole number of frames.
        chunk (byte-array (* 2 (quot sample-rate 10)))
        reader (daemon-thread
                (fn []
                  (try
                    (while (.get running)
                      (let [n (.read line chunk 0 (alength chunk))]
                        (when (pos? n)
                          (.write out chunk 0 n))))
                    (catch Throwable e
                      (logger/warn "[ECA] Audio recording stopped reading:" (.getMessage e)))))
                "ECA audio recorder")]
    (.start line)
    (.start reader)
    (fn stop-capture []
      ;; Stopping the line makes a pending read return.
      (.set running false)
      (.stop line)
      (.join reader 2000)
      ;; What the line still buffers once stopped.
      (let [available (- (.available line) (mod (.available line) 2))]
        (when (pos? available)
          (let [rest-bytes (byte-array available)
                n (.read line rest-bytes 0 available)]
            (when (pos? n)
              (.write out rest-bytes 0 n)))))
      (.close line)
      (.toByteArray out))))

(defn wav-bytes
  "A WAV file of the 16 kHz mono 16-bit LE PCM bytes: a 44-byte RIFF
   header followed by the data."
  ^bytes [^bytes pcm]
  (let [data-size (alength pcm)
        block-align (* channels (quot bits-per-sample 8))
        byte-rate (* sample-rate block-align)
        buf (doto (ByteBuffer/allocate (+ 44 data-size))
              (.order ByteOrder/LITTLE_ENDIAN))]
    (.put buf (.getBytes "RIFF" "US-ASCII"))
    (.putInt buf (int (+ 36 data-size)))
    (.put buf (.getBytes "WAVE" "US-ASCII"))
    (.put buf (.getBytes "fmt " "US-ASCII"))
    (.putInt buf (int 16)) ;; fmt chunk size
    (.putShort buf (short 1)) ;; PCM
    (.putShort buf (short channels))
    (.putInt buf (int sample-rate))
    (.putInt buf (int byte-rate))
    (.putShort buf (short block-align))
    (.putShort buf (short bits-per-sample))
    (.put buf (.getBytes "data" "US-ASCII"))
    (.putInt buf (int data-size))
    (.put buf pcm)
    (.array buf)))

(defn wav-base64
  "`wav-bytes` of PCM, base64-encoded for the webview."
  ^String [^bytes pcm]
  (.encodeToString (Base64/getEncoder) (wav-bytes pcm)))

(defn duration-ms
  "How long PCM bytes last."
  [^bytes pcm]
  (long (/ (* 1000 (alength pcm)) (* sample-rate channels (quot bits-per-sample 8)))))

;; key -> {:token t :status :starting}
;;      | {:token t :status :recording :stop! f :timer Future}
;;      | {:token t :status :stopped :pcm bytes}  (stopped by the safety net)
(defonce ^:private recordings* (atom {}))

(defonce ^:private ^ScheduledExecutorService timer-executor
  (Executors/newSingleThreadScheduledExecutor
   (reify ThreadFactory
     (newThread [_ runnable]
       (daemon-thread runnable "ECA audio recording timer")))))

(defn ^:private memoized-stop
  "STOP-FN called at most once: the safety net and a stop request may both
   stop the same capture, and both must get the same bytes."
  [stop-fn]
  (let [result (delay (stop-fn))]
    (fn [] @result)))

(defn begin-start!
  "Reserves KEY for a new recording, replacing any previous one. Quick:
   returns `{:token :previous}` for `complete-start!`."
  [key]
  (let [token (Object.)
        [old _] (swap-vals! recordings* assoc key {:token token :status :starting})]
    {:token token
     :previous (get old key)}))

(defn detach!
  "Takes KEY's recording out, so it can't be stopped twice nor replaced.
   Quick: `finish!` the returned state."
  [key]
  (let [[old _] (swap-vals! recordings* dissoc key)]
    (get old key)))

(defn finish!
  "Stops the detached recording STATE, if running, and returns its PCM
   bytes, or nil when nothing was recorded. Blocking."
  ^bytes [state]
  (case (:status state)
    :recording (do (some-> ^Future (:timer state) (.cancel false))
                   ((:stop! state)))
    :stopped (:pcm state)
    nil))

(defn ^:private auto-stop!
  "The safety net: stops KEY's recording TOKEN, keeping its PCM for the
   stop request that should still come."
  [key token]
  (let [state (get @recordings* key)]
    (when (and (identical? token (:token state))
               (= :recording (:status state)))
      (let [pcm ((:stop! state))]
        (logger/warn (format "[ECA] Audio recording stopped after %d s without a stop request."
                             (quot (duration-ms pcm) 1000)))
        (swap! recordings* (fn [recordings]
                             (if (identical? token (get-in recordings [key :token]))
                               (assoc recordings key {:token token :status :stopped :pcm pcm})
                               recordings)))))))

(defn complete-start!
  "Stops the PREVIOUS recording `begin-start!` replaced and starts
   recording for TOKEN. Blocking. Throws with a `user-message` when it
   can't record, or when the recording was cancelled or replaced while
   the microphone was opening."
  [key token previous]
  (try
    (finish! previous)
    (catch Throwable e
      (logger/warn "[ECA] Error discarding the previous audio recording:" (.getMessage e))))
  (let [stop! (memoized-stop
               (try
                 (open-capture!)
                 (catch Throwable e
                   ;; Nothing records for TOKEN: free its reservation.
                   (swap! recordings* (fn [recordings]
                                        (if (identical? token (get-in recordings [key :token]))
                                          (dissoc recordings key)
                                          recordings)))
                   (throw e))))
        [old _] (swap-vals! recordings*
                            (fn [recordings]
                              (if (identical? token (get-in recordings [key :token]))
                                (assoc recordings key {:token token :status :recording :stop! stop!})
                                recordings)))]
    (if (identical? token (get-in old [key :token]))
      (let [timer (.schedule timer-executor
                             ^Runnable (fn []
                                         (try
                                           (auto-stop! key token)
                                           (catch Throwable e
                                             (logger/error "[ECA] Error stopping audio recording:" e))))
                             (long max-recording-ms)
                             TimeUnit/MILLISECONDS)]
        (swap! recordings* (fn [recordings]
                             (if (identical? token (get-in recordings [key :token]))
                               (assoc-in recordings [key :timer] timer)
                               recordings)))
        nil)
      (do (stop!)
          (throw (recording-error "The recording was cancelled."))))))

(defn discard!
  "Drops KEY's recording, if any, e.g. when its tool window goes away.
   Stops the microphone on a worker thread."
  [key]
  (when-let [state (detach! key)]
    (future
      (try
        (finish! state)
        (catch Throwable e
          (logger/warn "[ECA] Error discarding audio recording:" (.getMessage e))))))
  nil)

(defn recording?
  "Whether KEY has a recording going on or waiting to be stopped."
  [key]
  (contains? @recordings* key))
