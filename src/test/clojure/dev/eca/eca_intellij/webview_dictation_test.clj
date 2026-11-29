(ns dev.eca.eca-intellij.webview-dictation-test
  "Voice dictation: the plugin records the microphone for the webview
   (JCEF's `http://eca` origin can't getUserMedia) and forwards the
   recording to the server's `audio/transcribe`. The microphone is
   replaced by a fake `open-capture!`: CI may have no capture device."
  (:require
   [clojure.test :refer [deftest is testing]]
   [dev.eca.eca-intellij.audio-recorder :as audio-recorder]
   [dev.eca.eca-intellij.test-fixtures :as fixt]
   [dev.eca.eca-intellij.webview :as webview])
  (:import
   [java.nio ByteBuffer ByteOrder]
   [java.util Base64]))

(set! *warn-on-reflection* true)

(def ^:private known-pcm
  "100 ms of a made-up 16-bit LE signal."
  (byte-array (map #(unchecked-byte (* 7 %)) (range 3200))))

(defn ^:private fake-capture
  "An `open-capture!` that records PCM, counting starts and stops in
   CALLS*."
  [calls* ^bytes pcm]
  (fn []
    (swap! calls* update :starts (fnil inc 0))
    (fn []
      (swap! calls* update :stops (fnil inc 0))
      pcm)))

(defn ^:private send! [project type data]
  (webview/handle (fixt/to-json-payload {:type type :data data}) project))

(defn ^:private reply-to [bridge type request-id]
  (->> (fixt/webview-of-type bridge type)
       (filter #(= request-id (get-in % [:data :requestId])))
       last
       :data))

(defmacro ^:private with-dictation
  "Runs body with a test project, the stub bridge and the fake microphone,
   dropping any recording left over."
  [[project bridge calls pcm] & body]
  `(fixt/with-test-project [~project]
     (fixt/with-stub-bridge ~bridge
       (let [~calls (atom {})]
         (with-redefs [audio-recorder/open-capture! (fake-capture ~calls ~pcm)]
           (try
             ~@body
             (finally
               (audio-recorder/detach! ~project))))))))

(defn ^:private wav-header
  "The fields of a 44-byte WAV header."
  [^bytes wav]
  (let [buf (doto (ByteBuffer/wrap wav) (.order ByteOrder/LITTLE_ENDIAN))
        ascii (fn [offset] (String. wav (int offset) 4 "US-ASCII"))]
    {:riff (ascii 0)
     :riff-size (.getInt buf 4)
     :wave (ascii 8)
     :fmt (ascii 12)
     :fmt-size (.getInt buf 16)
     :format (.getShort buf 20)
     :channels (.getShort buf 22)
     :sample-rate (.getInt buf 24)
     :byte-rate (.getInt buf 28)
     :block-align (.getShort buf 32)
     :bits-per-sample (.getShort buf 34)
     :data (ascii 36)
     :data-size (.getInt buf 40)}))

(deftest wav-bytes-builds-a-16khz-mono-16bit-wav
  (let [pcm (byte-array [1 2 3 4 5 6])
        wav (audio-recorder/wav-bytes pcm)]
    (is (= 50 (alength wav)))
    (is (= {:riff "RIFF" :riff-size 42 :wave "WAVE" :fmt "fmt " :fmt-size 16
            :format 1 :channels 1 :sample-rate 16000 :byte-rate 32000
            :block-align 2 :bits-per-sample 16 :data "data" :data-size 6}
           (wav-header wav)))
    (is (= [1 2 3 4 5 6] (vec (drop 44 wav))))
    (testing "an empty recording is a bare header"
      (is (= 44 (alength (audio-recorder/wav-bytes (byte-array 0))))))))

(deftest duration-ms-of-16khz-mono-16bit-pcm
  (is (= 100 (audio-recorder/duration-ms known-pcm)))
  (is (= 0 (audio-recorder/duration-ms (byte-array 0)))))

(deftest webview-ready-sends-host-recorder-capabilities
  (testing "Without editor/capabilities the webview never shows the mic, and
            it must come on every webview/ready (reloads included)."
    (fixt/with-test-project [project]
      (fixt/with-stub-bridge bridge
        (webview/handle (fixt/to-json-payload {:type "webview/ready"}) project)
        (webview/handle (fixt/to-json-payload {:type "webview/ready"}) project)
        (is (= [{:type "editor/capabilities"
                 :data {:dictation {:recorder "host"}}}
                {:type "editor/capabilities"
                 :data {:dictation {:recorder "host"}}}]
               (fixt/webview-of-type bridge "editor/capabilities")))
        (is (= "{\"type\":\"editor/capabilities\",\"data\":{\"dictation\":{\"recorder\":\"host\"}}}"
               (fixt/msg->json (fixt/last-to-webview-of-type bridge "editor/capabilities"))))))))

(deftest start-then-stop-replies-a-base64-wav
  (with-dictation [project bridge calls known-pcm]
    (send! project "editor/startAudioRecording" {:requestId "start-1"})
    (is (= {:requestId "start-1"} (reply-to bridge "editor/startAudioRecording" "start-1")))
    (is (audio-recorder/recording? project))
    (send! project "editor/stopAudioRecording" {:requestId "stop-1"})
    (let [{:keys [audio mimeType error]} (reply-to bridge "editor/stopAudioRecording" "stop-1")
          wav (.decode (Base64/getDecoder) ^String audio)]
      (is (nil? error))
      (is (= "audio/wav" mimeType))
      (is (= {:riff "RIFF" :riff-size (+ 36 3200) :wave "WAVE" :fmt "fmt " :fmt-size 16
              :format 1 :channels 1 :sample-rate 16000 :byte-rate 32000
              :block-align 2 :bits-per-sample 16 :data "data" :data-size 3200}
             (wav-header wav)))
      (is (= (vec known-pcm) (vec (drop 44 wav)))))
    (is (= {:starts 1 :stops 1} @calls))
    (is (not (audio-recorder/recording? project)))
    (testing "recording needs no server"
      (is (empty? (fixt/sent-to-server bridge))))))

(deftest recording-works-without-a-connected-server
  (with-dictation [project bridge _calls known-pcm]
    (with-redefs [dev.eca.eca-intellij.api/connected-client (constantly nil)]
      (send! project "editor/startAudioRecording" {:requestId "s"})
      (send! project "editor/stopAudioRecording" {:requestId "t"})
      (is (= {:requestId "s"} (reply-to bridge "editor/startAudioRecording" "s")))
      (is (string? (:audio (reply-to bridge "editor/stopAudioRecording" "t")))))))

(deftest stop-with-no-data-replies-nothing-was-recorded
  (with-dictation [project bridge _calls (byte-array 0)]
    (send! project "editor/startAudioRecording" {:requestId "s"})
    (send! project "editor/stopAudioRecording" {:requestId "t"})
    (is (= {:requestId "t" :error {:message "Nothing was recorded."}}
           (reply-to bridge "editor/stopAudioRecording" "t")))))

(deftest stop-without-a-recording-replies-nothing-was-recorded
  (with-dictation [project bridge calls known-pcm]
    (send! project "editor/stopAudioRecording" {:requestId "t"})
    (is (= {:requestId "t" :error {:message "Nothing was recorded."}}
           (reply-to bridge "editor/stopAudioRecording" "t")))
    (is (= {} @calls))))

(deftest start-failure-replies-the-microphone-error
  (with-dictation [project bridge _calls known-pcm]
    (with-redefs [audio-recorder/open-capture!
                  (fn [] (throw (ex-info "No microphone was found."
                                         {::audio-recorder/user-message "No microphone was found."})))]
      (send! project "editor/startAudioRecording" {:requestId "s"}))
    (is (= {:requestId "s" :error {:message "No microphone was found."}}
           (reply-to bridge "editor/startAudioRecording" "s")))
    (is (not (audio-recorder/recording? project))
        "a failed start leaves nothing to stop")
    (testing "an unexpected failure still reads as a sentence"
      (with-redefs [audio-recorder/open-capture! (fn [] (throw (RuntimeException. "boom")))]
        (send! project "editor/startAudioRecording" {:requestId "s2"}))
      (is (= {:requestId "s2" :error {:message "Could not use the microphone: boom"}}
             (reply-to bridge "editor/startAudioRecording" "s2"))))))

(deftest cancel-stops-and-drops-the-recording-without-reply
  (with-dictation [project bridge calls known-pcm]
    (send! project "editor/startAudioRecording" {:requestId "s"})
    (let [sent-before (count (fixt/sent-to-webview bridge))]
      (send! project "editor/cancelAudioRecording" {})
      (is (= sent-before (count (fixt/sent-to-webview bridge))) "no reply"))
    (is (= {:starts 1 :stops 1} @calls))
    (is (not (audio-recorder/recording? project)))
    (send! project "editor/stopAudioRecording" {:requestId "t"})
    (is (= "Nothing was recorded."
           (get-in (reply-to bridge "editor/stopAudioRecording" "t") [:error :message])))
    (testing "cancelling with nothing recording is a no-op"
      (send! project "editor/cancelAudioRecording" {})
      (is (= {:starts 1 :stops 1} @calls)))))

(deftest start-while-recording-discards-the-previous-recording
  (with-dictation [project bridge calls known-pcm]
    (send! project "editor/startAudioRecording" {:requestId "s1"})
    (send! project "editor/startAudioRecording" {:requestId "s2"})
    (is (= {:starts 2 :stops 1} @calls) "the first capture was stopped")
    (is (= {:requestId "s2"} (reply-to bridge "editor/startAudioRecording" "s2")))
    (send! project "editor/stopAudioRecording" {:requestId "t"})
    (is (string? (:audio (reply-to bridge "editor/stopAudioRecording" "t"))))
    (is (= {:starts 2 :stops 2} @calls))))

(deftest cancel-while-the-microphone-opens-drops-the-new-recording
  (testing "Recording messages apply in arrival order even though opening
            the microphone runs on a worker thread: a cancel arriving
            meanwhile must not leave the microphone recording."
    (with-dictation [project bridge calls known-pcm]
      (let [open (fake-capture calls known-pcm)]
        (with-redefs [audio-recorder/open-capture!
                      (fn []
                        (send! project "editor/cancelAudioRecording" {})
                        (open))]
          (send! project "editor/startAudioRecording" {:requestId "s"})))
      (is (= {:starts 1 :stops 1} @calls))
      (is (= {:requestId "s" :error {:message "The recording was cancelled."}}
             (reply-to bridge "editor/startAudioRecording" "s")))
      (is (not (audio-recorder/recording? project))))))

(deftest recording-stops-on-its-own-after-the-max-duration
  (testing "Safety net should the webview never ask to stop: the
            microphone stops, and a later stop still gets the audio."
    (with-dictation [project bridge calls known-pcm]
      (with-redefs [audio-recorder/max-recording-ms 50]
        (send! project "editor/startAudioRecording" {:requestId "s"})
        (loop [i 0]
          (when (and (< i 100) (not= 1 (:stops @calls)))
            (Thread/sleep 20)
            (recur (inc i)))))
      (is (= {:starts 1 :stops 1} @calls))
      (send! project "editor/stopAudioRecording" {:requestId "t"})
      (let [{:keys [audio]} (reply-to bridge "editor/stopAudioRecording" "t")]
        (is (= (vec known-pcm)
               (vec (drop 44 (.decode (Base64/getDecoder) ^String audio))))))
      (is (= {:starts 1 :stops 1} @calls) "stopped only once"))))

(deftest discard-drops-the-recording-when-the-webview-goes-away
  (with-dictation [project _bridge calls known-pcm]
    (send! project "editor/startAudioRecording" {:requestId "s"})
    (webview/discard-audio-recording! project)
    (is (not (audio-recorder/recording? project)))
    (loop [i 0]
      (when (and (< i 100) (not= 1 (:stops @calls)))
        (Thread/sleep 20)
        (recur (inc i))))
    (is (= {:starts 1 :stops 1} @calls))))

(deftest audio-transcribe-is-forwarded-and-replied
  (fixt/with-test-project [project]
    (fixt/with-stub-bridge bridge
      (fixt/stub-reply! bridge :audio/transcribe {:text "hello world" :provider "openai"
                                                  :model "openai/gpt-transcribe"})
      (send! project "audio/transcribe" {:requestId "tr-1" :chatId "c1" :model "openai/gpt-5"
                                         :audio "UklGRg==" :mimeType "audio/wav" :language "en"})
      (is (= [:request :audio/transcribe {:chatId "c1" :model "openai/gpt-5"
                                          :audio "UklGRg==" :mimeType "audio/wav" :language "en"}]
             (fixt/last-to-server-of bridge :audio/transcribe))
          "the params minus requestId")
      (is (= {:requestId "tr-1" :text "hello world" :provider "openai"
              :model "openai/gpt-transcribe"}
             (reply-to bridge "audio/transcribe" "tr-1"))))))

(deftest audio-transcribe-error-replies-the-server-message
  (fixt/with-test-project [project]
    (fixt/with-stub-bridge bridge
      (fixt/stub-reply! bridge :audio/transcribe
                        {:error {:code -32603 :message "Your anthropic login can't transcribe audio."}})
      (send! project "audio/transcribe" {:requestId "tr-2" :audio "UklGRg==" :mimeType "audio/wav"})
      (is (= [:request :audio/transcribe {:audio "UklGRg==" :mimeType "audio/wav"}]
             (fixt/last-to-server-of bridge :audio/transcribe)))
      (is (= {:requestId "tr-2"
              :error {:code "rpc_error" :message "Your anthropic login can't transcribe audio."}}
             (reply-to bridge "audio/transcribe" "tr-2"))))))

(deftest audio-transcribe-without-a-server-replies-an-error
  (fixt/with-test-project [project]
    (fixt/with-stub-bridge bridge
      (with-redefs [dev.eca.eca-intellij.api/connected-client (constantly nil)]
        (send! project "audio/transcribe" {:requestId "tr-3" :audio "UklGRg==" :mimeType "audio/wav"}))
      (is (empty? (fixt/sent-to-server bridge)))
      (is (= {:requestId "tr-3" :error {:message "The ECA server isn't running."}}
             (reply-to bridge "audio/transcribe" "tr-3"))))))
