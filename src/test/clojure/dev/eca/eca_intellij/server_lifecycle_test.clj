(ns dev.eca.eca-intellij.server-lifecycle-test
  "Tests for server.clj's status broadcast + config.clj's OS-aware
   download path. The Windows .exe suffix (regression b27d515) and the
   listener-keys log line (added so blank-webview bug reports can be
   correlated with whether :webview was reached) both live here."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [com.github.ericdallo.clj4intellij.tasks :as tasks]
   [dev.eca.eca-intellij.api :as api]
   [dev.eca.eca-intellij.config :as config]
   [dev.eca.eca-intellij.db :as db]
   [dev.eca.eca-intellij.notification :as notification]
   [dev.eca.eca-intellij.server :as server]
   [dev.eca.eca-intellij.test-fixtures :as fixt])
  (:import
   [java.io File]))

(deftest broadcast-status-fans-out-to-every-registered-listener
  (testing "Each listener registered under :on-status-changed-fns must
            receive (project, status). :webview is the listener wired
            in tool_window.clj's onLoadingStateChange; missing it on
            broadcast time is the exact symptom that motivated the
            structured per-broadcast log line in server.clj."
    (fixt/with-test-project [project]
      (let [hits-webview (atom [])
            hits-statusbar (atom [])]
        (db/assoc-in project [:on-status-changed-fns]
                     {:webview (fn [p s] (swap! hits-webview conj [p s]))
                      :status-bar (fn [p s] (swap! hits-statusbar conj [p s]))})
        (#'server/broadcast-status! project :running)
        (is (= 1 (count @hits-webview)))
        (is (= 1 (count @hits-statusbar)))
        (is (= :running (-> @hits-webview first second)))
        (is (= project (-> @hits-webview first first)))))))

(deftest broadcast-status-with-no-listeners-does-not-throw
  (fixt/with-test-project [project]
    (is (nil? (#'server/broadcast-status! project :stopped)))))

(deftest broadcast-status-throwing-listener-propagates
  (testing "Current contract: production uses `run!` which does NOT
            catch. Listeners are expected to be tame (status-bar update,
            webview send-msg). If we ever want isolation across
            listeners, broadcast-status! needs a try/catch and this test
            should flip to assert siblings still fire."
    (fixt/with-test-project [project]
      (db/assoc-in project [:on-status-changed-fns]
                   {:throwy (fn [_ _] (throw (ex-info "boom" {})))})
      (is (thrown? clojure.lang.ExceptionInfo
                   (#'server/broadcast-status! project :running))))))

(deftest download-server-path-uses-exe-suffix-on-windows
  (testing "Regression b27d515: on Windows the auto-downloaded server
            must land as `eca.exe`; without the extension the
            existence-check would always miss and we would re-download
            on every IDE start."
    (with-redefs [config/windows? (constantly true)]
      (is (= "eca.exe" (.getName (config/download-server-path)))))))

(deftest download-server-path-uses-no-extension-on-other-os
  (with-redefs [config/windows? (constantly false)]
    (is (= "eca" (.getName (config/download-server-path))))))

(deftest status-reads-current-db-status
  (fixt/with-test-project [project
                           :initial-db {:status :starting}]
    (is (= :starting (server/status project)))))

(deftest on-initialized-preserves-mcp-servers-cache
  (testing "Regression: issue #22. Before the fix, on-initialized did
            `(update-in [:session] (fn [_] {...}))` which wiped any
            keys populated before `initialized` completed. The ECA
            server can send `tool/serverUpdated` notifications ahead
            of the `initialized` reply (especially for cached MCP
            servers that come up fast), so wiping `:mcp-servers`
            here was the root cause of the empty Settings -> MCPs
            tab. on-initialized must MERGE into the existing
            session, not replace it."
    (fixt/with-test-project [project
                             :initial-db {:session
                                          {:mcp-servers
                                           {"foo" {:name "foo"
                                                   :status "running"}}}}]
      (#'server/on-initialized {:models [{:id "claude"}]
                                :chat-agents [{:id "agent"}]
                                :chat-default-agent "agent"
                                :chat-default-model "claude"
                                :chat-welcome-message "hi"}
                               project)
      (let [session (db/get-in project [:session])]
        (is (= {"foo" {:name "foo" :status "running"}}
               (:mcp-servers session))
            ":mcp-servers populated before initialized MUST survive")
        (is (= [{:id "claude"}] (:models session)))
        (is (= "claude" (:chat-selected-model session)))
        (is (= "hi" (:welcome-message session)))))))

(deftest sha256-hex-computes-file-digest
  (let [f (File/createTempFile "eca-sha-test" ".bin")]
    (try
      (spit f "hello")
      (is (= "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
             (#'server/sha256-hex f)))
      (finally
        (.delete f)))))

(deftest expected-sha256-reads-published-digest
  (testing "Reads the bare-hex digest the eca release workflow publishes as
            `<artifact>.sha256` (shasum -a 256 | awk '{print $1}'). Part of
            the download-integrity fix: downloads used to be unzipped
            straight from the network stream with no verification, so a
            truncated transfer produced a corrupt binary that macOS
            SIGKILLs for an invalid code signature."
    (let [artifact (File/createTempFile "eca-artifact" ".zip")
          checksum-file (io/file (str (.getCanonicalPath artifact) ".sha256"))
          digest (apply str (repeat 64 "a"))]
      (try
        (spit checksum-file (str digest "\n"))
        (is (= digest (#'server/expected-sha256 (.getCanonicalPath artifact))))
        (finally
          (.delete artifact)
          (.delete checksum-file))))))

(deftest expected-sha256-tolerates-hex-filename-format-and-case
  (let [artifact (File/createTempFile "eca-artifact" ".zip")
        checksum-file (io/file (str (.getCanonicalPath artifact) ".sha256"))
        digest (apply str (repeat 64 "b"))]
    (try
      (spit checksum-file (str (string/upper-case digest) "  eca-native-macos-aarch64.zip\n"))
      (is (= digest (#'server/expected-sha256 (.getCanonicalPath artifact))))
      (finally
        (.delete artifact)
        (.delete checksum-file)))))

(deftest expected-sha256-returns-nil-on-malformed-content
  (testing "A checksum endpoint answering with an error page must disable
            verification, not install garbage or hard-fail the download."
    (let [artifact (File/createTempFile "eca-artifact" ".zip")
          checksum-file (io/file (str (.getCanonicalPath artifact) ".sha256"))]
      (try
        (spit checksum-file "<html>Not Found</html>")
        (is (nil? (#'server/expected-sha256 (.getCanonicalPath artifact))))
        (finally
          (.delete artifact)
          (.delete checksum-file))))))

(deftest expected-sha256-returns-nil-when-checksum-file-missing
  (is (nil? (#'server/expected-sha256
             (str "/nonexistent/eca-" (System/nanoTime) ".zip")))))

(deftest version-from-release-redirect-parses-tag-url
  (testing "The GitHub /releases/latest redirect Location header points at
            /releases/tag/<version>; that trailing segment is the latest
            *published* release version."
    (is (= "0.148.0"
           (#'server/version-from-release-redirect
            "https://github.com/editor-code-assistant/eca/releases/tag/0.148.0")))
    (is (= "0.148.0"
           (#'server/version-from-release-redirect
            "https://github.com/editor-code-assistant/eca/releases/tag/0.148.0\n")))))

(deftest version-from-release-redirect-nil-on-absent-or-malformed
  (is (nil? (#'server/version-from-release-redirect nil)))
  (is (nil? (#'server/version-from-release-redirect
             "https://github.com/editor-code-assistant/eca/releases")))
  (is (nil? (#'server/version-from-release-redirect
             "https://github.com/editor-code-assistant/eca/releases/tag/"))))

(deftest download-failure-falls-back-to-existing-binary
  (testing "Regression (JetBrains plugin-checker build 365160, 2026-07-22):
            during an eca release window the advertised latest version can
            precede its artifacts by many minutes, so the artifact download
            404s (FileNotFoundException). With a previously downloaded binary
            on disk, startup must warn and reuse it instead of failing."
    (fixt/with-test-project [project]
      (let [existing (File/createTempFile "eca-server" nil)
            notifications (atom [])]
        (try
          (with-redefs [server/download-server! (fn [& _]
                                                  (throw (java.io.FileNotFoundException.
                                                          "https://github.com/.../eca-native-static-linux-amd64.zip")))
                        notification/show-notification! (fn [n] (swap! notifications conj n))
                        config/installed-server-path (constantly existing)]
            (is (= existing (#'server/download-or-use-existing! project nil "9.9.9"))
                "start! must spawn the previously installed binary")
            (is (= :warning (:type (first @notifications)))))
          (finally
            (.delete existing)))))))

(deftest download-failure-without-existing-binary-returns-nil
  (testing "Same checker regression: with no previously downloaded binary the
            failure is surfaced as a user notification and a nil return --
            never an exception bubbling into Logger.error, which JetBrains'
            InstallPluginTest counts as a plugin failure."
    (fixt/with-test-project [project]
      (let [notifications (atom [])]
        (with-redefs [server/download-server! (fn [& _]
                                                (throw (java.io.FileNotFoundException. "404")))
                      notification/show-notification! (fn [n] (swap! notifications conj n))
                      config/installed-server-path (constantly nil)]
          (is (nil? (#'server/download-or-use-existing! project nil "9.9.9")))
          (is (= :error (:type (first @notifications)))))))))

(deftest download-non-io-failure-propagates
  (testing "Non-environmental failures (e.g. checksum mismatch ex-info) are
            potential plugin/release bugs and must keep propagating to
            start!'s catch, where they are logged as real errors."
    (fixt/with-test-project [project]
      (with-redefs [server/download-server! (fn [& _]
                                              (throw (ex-info "Checksum mismatch" {})))]
        (is (thrown? clojure.lang.ExceptionInfo
                     (#'server/download-or-use-existing! project nil "9.9.9")))))))

(defn- temp-dir ^File []
  (.toFile (java.nio.file.Files/createTempDirectory
            "eca-plugin-test" (into-array java.nio.file.attribute.FileAttribute []))))

(defn- delete-recursively [^File f]
  (doseq [^File x (reverse (file-seq f))] (.delete x)))

(defmacro ^:private with-plugin-dir
  "Runs body with `config/plugin-path` pointing at a fresh temp dir bound
   to `sym`, on a non-Windows layout."
  [[sym] & body]
  `(let [~sym (temp-dir)]
     (try
       (with-redefs [config/plugin-path (constantly ~sym)
                     config/windows? (constantly false)]
         ~@body)
       (finally
         (delete-recursively ~sym)))))

(defn- write-binary! ^File [^File f content]
  (io/make-parents f)
  (spit f content)
  f)

(defn- zip-bytes ^bytes [entry-name content]
  (let [out (java.io.ByteArrayOutputStream.)]
    (with-open [zip (java.util.zip.ZipOutputStream. out)]
      (.putNextEntry zip (java.util.zip.ZipEntry. ^String entry-name))
      (.write zip (.getBytes ^String content "UTF-8"))
      (.closeEntry zip))
    (.toByteArray out)))

(deftest versioned-server-path-puts-each-version-in-its-own-dir
  (testing "eca-emacs#355: each version lives in versions/<version>/ so
            installing one never replaces the binary other projects'
            servers run. Keeps the Windows .exe suffix (b27d515)."
    (with-redefs [config/plugin-path (constantly (io/file "/plugins/eca-intellij"))
                  config/windows? (constantly false)]
      (is (= (io/file "/plugins/eca-intellij" "versions" "0.148.1" "eca")
             (config/versioned-server-path "0.148.1")))
      (is (= (io/file "/plugins/eca-intellij" "versions")
             (config/server-versions-path))))
    (with-redefs [config/windows? (constantly true)]
      (is (= "eca.exe" (.getName (config/versioned-server-path "0.148.1"))))
      (is (= "0.148.1" (.getName (.getParentFile (config/versioned-server-path "0.148.1"))))))))

(deftest installed-server-path-prefers-current-version-then-legacy
  (with-plugin-dir [dir]
    (is (nil? (config/installed-server-path)))
    (let [legacy (write-binary! (config/download-server-path) "legacy")]
      (testing "the legacy binary keeps starting while it's the only one"
        (spit (config/download-server-version-path) "1.0.0")
        (is (= legacy (config/installed-server-path))))
      (testing "the current version's binary once installed"
        (let [versioned (write-binary! (config/versioned-server-path "1.0.0") "new")]
          (is (= versioned (config/installed-server-path))))))))

(deftest version-older-compares-numeric-segments
  (is (true? (#'server/version-older? "0.9.0" "0.10.0")))
  (is (true? (#'server/version-older? "0.148" "0.148.1")))
  (is (false? (#'server/version-older? "0.148.1" "0.148.1")))
  (is (false? (#'server/version-older? "1.0.0" "0.200.0")))
  (is (false? (#'server/version-older? "foo" "1.0.0"))))

(deftest download-server-installs-into-versioned-dir
  (testing "eca-emacs#355: the download lands at versions/<v>/eca through a
            unique stage dir (removed afterwards) and only then the version
            marker is written."
    (with-plugin-dir [dir]
      (fixt/with-test-project [project]
        (with-redefs [tasks/set-progress (fn [& _])
                      server/fetch-artifact! (fn [_ ^File dest]
                                               (io/copy (zip-bytes "eca" "new-binary") dest))
                      server/expected-sha256 (constantly nil)
                      server/prune-old-servers-async! (fn [])]
          (let [target (#'server/download-server! project nil "1.0.0")]
            (is (= (config/versioned-server-path "1.0.0") target))
            (is (= "new-binary" (slurp target)))
            (is (.canExecute ^File target))
            (is (= "1.0.0" (config/current-server-version)))
            (is (= #{"versions" "eca-version"}
                   (set (map #(.getName ^File %) (.listFiles ^File dir))))
                "the stage dir must be deleted")))))))

(deftest download-server-keeps-an-existing-version
  (testing "eca-emacs#355: an installed version may be running (installed by
            another project starting at once): it must be kept, not
            overwritten, and the install still counts as successful."
    (with-plugin-dir [dir]
      (fixt/with-test-project [project]
        (let [existing (write-binary! (config/versioned-server-path "1.0.0") "running-binary")]
          (with-redefs [tasks/set-progress (fn [& _])
                        server/fetch-artifact! (fn [_ ^File dest]
                                                 (io/copy (zip-bytes "eca" "new-binary") dest))
                        server/expected-sha256 (constantly nil)
                        server/prune-old-servers-async! (fn [])]
            (is (= existing (#'server/download-server! project nil "1.0.0")))
            (is (= "running-binary" (slurp existing)))
            (is (= "1.0.0" (config/current-server-version)))
            (is (= #{"versions" "eca-version"}
                   (set (map #(.getName ^File %) (.listFiles ^File dir)))))))))))

(deftest download-server-checksum-mismatch-installs-nothing
  (with-plugin-dir [dir]
    (fixt/with-test-project [project]
      (with-redefs [tasks/set-progress (fn [& _])
                    server/fetch-artifact! (fn [_ ^File dest]
                                             (io/copy (zip-bytes "eca" "new-binary") dest))
                    server/expected-sha256 (constantly (apply str (repeat 64 "0")))
                    server/prune-old-servers-async! (fn [])]
        (is (thrown? clojure.lang.ExceptionInfo
                     (#'server/download-server! project nil "1.0.0")))
        (is (not (.exists (config/versioned-server-path "1.0.0"))))
        (is (nil? (config/current-server-version)))
        (is (= [] (vec (.listFiles ^File dir))) "the stage dir must be deleted")))))

(deftest prune-keeps-in-use-and-newer-versions
  (testing "eca-emacs#355: older versions no process runs get deleted; ones a
            process runs (on macOS it would lose file access), newer ones
            (maybe being installed elsewhere) and the current one stay."
    (with-plugin-dir [dir]
      (let [unused (write-binary! (config/versioned-server-path "0.9.0") "a")
            by-command (write-binary! (config/versioned-server-path "0.9.1") "b")
            by-command-line (write-binary! (config/versioned-server-path "0.9.2") "c")
            current (write-binary! (config/versioned-server-path "1.0.0") "d")
            newer (write-binary! (config/versioned-server-path "2.0.0") "e")
            legacy (write-binary! (config/download-server-path) "f")]
        (spit (config/download-server-version-path) "1.0.0")
        (with-redefs [server/running-processes
                      (constantly [{:command (.getCanonicalPath by-command)}
                                   {:command "/usr/bin/java"
                                    :command-line (str (.getAbsolutePath by-command-line) " server")}])]
          (#'server/prune-old-servers!))
        (is (not (.exists (.getParentFile unused))))
        (is (.exists by-command))
        (is (.exists by-command-line))
        (is (.exists current))
        (is (.exists newer))
        (is (not (.exists legacy)) "the unused legacy binary goes too")))))

(deftest prune-keeps-legacy-binary-in-use
  (with-plugin-dir [dir]
    (let [old (write-binary! (config/versioned-server-path "0.9.0") "a")
          legacy (write-binary! (config/download-server-path) "f")]
      (write-binary! (config/versioned-server-path "1.0.0") "d")
      (spit (config/download-server-version-path) "1.0.0")
      (with-redefs [server/running-processes
                    (constantly [{:command (str (.getCanonicalPath legacy) " (deleted)")}])]
        (#'server/prune-old-servers!))
      (is (.exists legacy))
      (is (not (.exists old))))))

(deftest prune-deletes-nothing-without-current-binary-or-process-list
  (with-plugin-dir [dir]
    (let [old (write-binary! (config/versioned-server-path "0.9.0") "a")
          legacy (write-binary! (config/download-server-path) "f")]
      (testing "the current version isn't installed (e.g. only legacy)"
        (spit (config/download-server-version-path) "1.0.0")
        (with-redefs [server/running-processes (constantly [])]
          (#'server/prune-old-servers!))
        (is (.exists old))
        (is (.exists legacy)))
      (testing "processes can't be listed"
        (write-binary! (config/versioned-server-path "1.0.0") "d")
        (with-redefs [server/running-processes (fn [] (throw (SecurityException. "denied")))]
          (is (nil? (#'server/prune-old-servers!))))
        (is (.exists old))
        (is (.exists legacy))))))

(deftest prune-deletes-stale-downloads
  (testing "downloads abandoned over an hour ago (e.g. the IDE quit
            mid-download) are deleted, while recent ones may belong to a
            download still running for another project"
    (with-plugin-dir [dir]
      (let [stale (io/file dir ".download-stale")
            recent (io/file dir ".download-recent")
            legacy-zip (io/file dir "eca.zip.tmp")
            two-hours-ago (- (System/currentTimeMillis) (* 2 60 60 1000))]
        (write-binary! (io/file stale "eca.zip") "zip")
        (write-binary! (io/file recent "eca.zip") "zip")
        (write-binary! legacy-zip "zip")
        (.setLastModified stale two-hours-ago)
        (.setLastModified legacy-zip two-hours-ago)
        (with-redefs [server/running-processes (constantly [])]
          (#'server/prune-old-servers!))
        (is (not (.exists stale)))
        (is (not (.exists legacy-zip)))
        (is (.exists recent))))))

(deftest invalidate-keeps-an-in-use-version
  (testing "eca-emacs#355: a binary SIGKILLed at startup is deleted so the
            re-download installs a fresh copy, unless another project's
            server runs it (so it isn't broken)."
    (with-plugin-dir [dir]
      (let [binary (write-binary! (config/versioned-server-path "1.0.0") "d")]
        (spit (config/download-server-version-path) "1.0.0")
        (with-redefs [server/running-processes
                      (constantly [{:command (.getCanonicalPath binary)}])]
          (#'server/invalidate-downloaded-server! binary))
        (is (.exists binary))
        (is (nil? (config/current-server-version)) "next start re-downloads")
        (spit (config/download-server-version-path) "1.0.0")
        (with-redefs [server/running-processes (constantly [])]
          (#'server/invalidate-downloaded-server! binary))
        (is (not (.exists (.getParentFile binary))))
        (is (nil? (config/current-server-version)))))))

(deftest invalidate-deletes-unused-legacy-binary
  (with-plugin-dir [dir]
    (let [legacy (write-binary! (config/download-server-path) "f")]
      (with-redefs [server/running-processes (constantly [])]
        (#'server/invalidate-downloaded-server! legacy))
      (is (not (.exists legacy)))
      (is (.exists dir)))))

(deftest shutdown-works-when-server-stuck-starting
  (testing "Regression: shutdown! was gated on api/connected-client, which
            only returns a client while status is :running. A stuck-starting
            server could not be stopped or restarted, and the status-bar
            restart action then spawned a second process next to the
            orphaned one. shutdown! must reach :stopped from any status."
    (fixt/with-test-project [project
                             :initial-db {:status :starting}]
      (let [statuses (atom [])]
        (db/assoc-in project [:on-status-changed-fns :test]
                     (fn [_ s] (swap! statuses conj s)))
        (server/shutdown! project)
        (is (= :stopped (db/get-in project [:status])))
        (is (= [:stopped] @statuses))))))

(deftest shutdown-does-not-hang-on-dead-server
  (testing "Regression: shutdown! bare-deref'd the :shutdown request; when
            the server process had already died the promise never delivered
            and the restart action hung forever. The deref is now bounded,
            so shutdown! completes and still cleans up."
    (fixt/with-test-project [project
                             :initial-db {:status :running
                                          :client ::dead-client}]
      (with-redefs [api/request! (fn [_ _] (promise)) ; never delivered
                    api/notify! (fn [_ _] nil)]
        (let [done (future (server/shutdown! project))]
          (is (not= ::timeout (deref done 15000 ::timeout))
              "shutdown! must return within its bounded timeout")
          (is (= :stopped (db/get-in project [:status]))))))))

(deftest start-ignores-reentry-while-already-starting
  (testing "Regression: start! unconditionally kicked a new background
            startup task; invoking it while :starting (e.g. project open
            racing the status-bar restart action during a slow first
            download) spawned a duplicate server process."
    (fixt/with-test-project [project
                             :initial-db {:status :starting}]
      (let [task-runs (atom 0)]
        (with-redefs [tasks/run-background-task! (fn [& _] (swap! task-runs inc))]
          (server/start! project)
          (is (zero? @task-runs))
          (is (= :starting (db/get-in project [:status]))))))))
