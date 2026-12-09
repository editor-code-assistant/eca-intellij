(ns dev.eca.eca-intellij.server
  (:require
   [babashka.process :as p]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [com.github.ericdallo.clj4intellij.logger :as logger]
   [com.github.ericdallo.clj4intellij.tasks :as tasks]
   [dev.eca.eca-intellij.api :as api]
   [dev.eca.eca-intellij.config :as config]
   [dev.eca.eca-intellij.db :as db]
   [dev.eca.eca-intellij.log-store :as log-store]
   [dev.eca.eca-intellij.notification :as notification])
  (:import
   [com.github.ericdallo.clj4intellij ClojureClassLoader]
   [com.intellij.openapi.application ApplicationInfo]
   [com.intellij.openapi.project Project]
   [com.intellij.util EnvironmentUtil]
   [java.io File IOException InputStream]
   [java.lang ProcessHandle]
   [java.math BigInteger]
   [java.net HttpURLConnection URI]
   [java.nio.file CopyOption FileAlreadyExistsException Files]
   [java.nio.file.attribute FileAttribute]
   [java.security MessageDigest]
   [java.util.stream Stream]
   [java.util.zip ZipInputStream]))

(set! *warn-on-reflection* true)

(def ^:private client-capabilities
  {:code-assistant {:chat true
                    :editor {:diagnostics true
                             :definition true
                             :references true}
                    :chat-capabilities {:ask-question true}}})

(def ^:private artifacts
  {:linux {:amd64 "eca-native-static-linux-amd64.zip"
           :aarch64 "eca-native-linux-aarch64.zip"}
   :macos {:amd64 "eca-native-macos-amd64.zip"
           :aarch64 "eca-native-macos-aarch64.zip"}
   :windows {:amd64 "eca-native-windows-amd64.zip"}})

(defn ^:private broadcast-status!
  "Notify every registered `:on-status-changed-fns` listener of `status` for
   `project`, logging which listener keys are present so blank-webview bug
   reports can be correlated with whether the `:webview` listener was reached
   at broadcast time. The listener set is small (typically `:webview` plus
   `:status-bar`), so logging the keys verbatim is safe."
  [^Project project status]
  (let [listeners (db/get-in project [:on-status-changed-fns])]
    (logger/info (format "[ECA] Broadcasting status %s for project %s (listeners=%s)"
                         status
                         (.getName project)
                         (vec (keys listeners))))
    (run! #(% project status) (vals listeners))))

(defn ^:private clean-up-server [^Project project]
  (let [server-process (db/get-in project [:server-process])]
    (when (some-> server-process p/alive?)
      (p/destroy server-process)))
  (db/update-in project [] (fn [db]
                             (assoc db :status :stopped
                                    :client nil
                                    :server-process nil)))
  (broadcast-status! project :stopped))

(defn ^:private os-name []
  (let [os-name (string/lower-case (System/getProperty "os.name" "generic"))]
    (cond
      (string/includes? os-name "win") :windows
      (string/includes? os-name "mac") :macos
      :else :linux)))

(defn ^:private os-arch []
  (if (= "aarch64" (System/getProperty "os.arch"))
    :aarch64
    :amd64))

(def ^:private latest-release-uri
  "https://github.com/editor-code-assistant/eca/releases/latest")

(def ^:private download-artifact-uri
  "https://github.com/editor-code-assistant/eca/releases/download/%s/%s")

(defn ^:private version-from-release-redirect
  "Extracts the version from a GitHub `/releases/latest` redirect Location
   header (`https://github.com/<org>/<repo>/releases/tag/<version>`).
   Nil when absent or not a tag URL."
  [location]
  (some-> location (string/split #"/tag/") second string/trim not-empty))

(defn ^:private latest-version!
  "Resolves the latest *published* ECA release version by reading the
   Location header of the GitHub `/releases/latest` redirect.

   The previous source (`resources/ECA_VERSION` on master) races the release
   pipeline: the file is bumped when the release tag is cut, up to ~1h before
   the native artifacts finish building/uploading, so downloads during that
   window 404 (exactly what JetBrains' marketplace plugin checker hit with
   0.148.1). The redirect can only ever point at a published release.
   Returns nil when it cannot be resolved (e.g. offline)."
  []
  (try
    (let [^HttpURLConnection conn (.openConnection (.toURL (URI. latest-release-uri)))]
      (try
        (doto conn
          (.setInstanceFollowRedirects false)
          (.setConnectTimeout 10000)
          (.setReadTimeout 10000)
          (.setRequestMethod "HEAD"))
        (version-from-release-redirect (.getHeaderField conn "Location"))
        (finally
          (.disconnect conn))))
    (catch Exception e
      (logger/warn "Could not resolve latest ECA version:" (.getMessage e))
      nil)))

(defn ^:private unzip-file [input ^File dest-file]
  (with-open [stream (-> input io/input-stream ZipInputStream.)]
    (loop [entry (.getNextEntry stream)]
      (when entry
        (if (.isDirectory entry)
          (when-not (.exists dest-file)
            (.mkdirs dest-file))
          (clojure.java.io/copy stream dest-file))
        (recur (.getNextEntry stream))))))

(defn ^:private sha256-hex [^File file]
  (let [digest (MessageDigest/getInstance "SHA-256")
        buffer (byte-array 8192)]
    (with-open [^InputStream in (io/input-stream file)]
      (loop []
        (let [n (.read in buffer)]
          (when-not (neg? n)
            (when (pos? n)
              (.update digest buffer 0 n))
            (recur)))))
    (format "%064x" (BigInteger. 1 (.digest digest)))))

(defn ^:private expected-sha256
  "Fetches the sha256 digest published alongside the release artifact
   (`<artifact-uri>.sha256`). Returns nil when unavailable or malformed so
   releases without checksums still install."
  [artifact-uri]
  (try
    (let [sha (some-> (slurp (str artifact-uri ".sha256"))
                      string/trim
                      (string/split #"\s+")
                      first
                      string/lower-case)]
      (if (and sha (re-matches #"[0-9a-f]{64}" sha))
        sha
        (do (logger/warn "Unexpected content in checksum file for" artifact-uri)
            nil)))
    (catch Exception e
      (logger/warn "Could not fetch checksum for" artifact-uri ":" (.getMessage e))
      nil)))

(defn ^:private version-segments
  "The numeric segments of `version`, e.g. [0 148 1] for \"0.148.1\"."
  [version]
  (mapv #(BigInteger. ^String %) (re-seq #"\d+" (str version))))

(defn ^:private version-older?
  "True when `version` is older than `other`, comparing numeric segments
   (missing ones count as 0). False when either has no numeric segment, so
   unexpected directory names are never deemed old."
  [version other]
  (let [a (version-segments version)
        b (version-segments other)
        n (max (count a) (count b))
        pad #(into % (repeat (- n (count %)) BigInteger/ZERO))]
    (boolean (and (seq a) (seq b)
                  (neg? (compare (pad a) (pad b)))))))

(defn ^:private running-processes
  "The executable path and command line of every running process the OS
   tells about (`ProcessHandle` works on Linux, macOS and Windows). Throws
   when processes can't be listed: callers must then delete nothing."
  []
  (let [^Stream stream (ProcessHandle/allProcesses)]
    (try
      (into []
            (map (fn [^ProcessHandle handle]
                   (let [info (.info handle)]
                     {:command (.orElse (.command info) nil)
                      :command-line (.orElse (.commandLine info) nil)})))
            (iterator-seq (.iterator stream)))
      (finally
        (.close stream)))))

(defn ^:private runs?
  "True when one of `processes` runs `path`, a binary or a directory (then
   anything inside it). Matches the absolute and canonical paths; matching
   more than needed only keeps a binary longer."
  [processes ^File path]
  (let [dir? (.isDirectory path)
        names (->> [(.getAbsolutePath path)
                    (try (.getCanonicalPath path) (catch IOException _ nil))]
                   (remove nil?)
                   (map #(if dir? (str % File/separator) %))
                   distinct)]
    (boolean
     (some (fn [{:keys [^String command ^String command-line]}]
             (some (fn [^String name]
                     (or (and command (.startsWith command name))
                         (and command-line (.contains command-line name))))
                   names))
           processes))))

(defn ^:private delete-tree!
  "Deletes `file`, a directory recursively, ignoring failures (e.g. Windows
   refusing to delete a running binary)."
  [^File file]
  (doseq [^File f (reverse (file-seq file))]
    (try (.delete f) (catch Exception _ nil))))

(defn ^:private old-version-dirs
  "Directories of the installed versions older than `current`. Never the
   newer ones: another project or IDE may be installing them."
  [current]
  (->> (.listFiles (config/server-versions-path))
       (filter (fn [^File dir]
                 (and (.isDirectory dir)
                      (version-older? (.getName dir) current))))))

(def ^:private stale-download-ms
  "Age after which the files of a download count as abandoned."
  (* 60 60 1000))

(defn ^:private delete-stale-downloads!
  "Deletes the stage directories of downloads abandoned over an hour ago
   (e.g. the IDE quit mid-download), and the temp files downloads left
   before each version had its own directory. Recent ones may belong to a
   download still running for another project or IDE."
  []
  (let [cutoff (- (System/currentTimeMillis) ^long stale-download-ms)
        legacy (.getCanonicalPath (config/download-server-path))]
    (doseq [^File file (concat (filter (fn [^File file]
                                         (.startsWith (.getName file) ".download-"))
                                       (.listFiles ^File (config/plugin-path)))
                               [(io/file (str legacy ".zip.tmp"))
                                (io/file (str legacy ".tmp"))])]
      (when (and (.exists file) (< (.lastModified file) cutoff))
        (delete-tree! file)))))

(defn ^:private prune-old-servers!
  "Deletes the installed server binaries no process runs anymore: the
   version directories older than the current version and the legacy
   `download-server-path` binary, once the current version is installed.
   A binary still running stays: on macOS a process running a deleted
   binary loses file access (eca-emacs#355). Lists processes only when
   there is something to delete. Also deletes stale downloads. Never
   throws."
  []
  (try
    (delete-stale-downloads!)
    (let [current (config/current-server-version)
          ^File binary (some-> current config/versioned-server-path)]
      (when (and binary (.exists binary))
        (let [old-dirs (old-version-dirs current)
              legacy (config/download-server-path)]
          (when (or (seq old-dirs) (.exists legacy))
            (let [processes (running-processes)]
              (when (and (.exists legacy) (not (runs? processes legacy)))
                (logger/info "Deleting legacy ECA server" (str legacy))
                (delete-tree! legacy))
              (doseq [^File dir old-dirs]
                (when-not (runs? processes dir)
                  (logger/info "Deleting old ECA server" (str dir))
                  (delete-tree! dir))))))))
    (catch Exception e
      (logger/warn "Could not delete old ECA servers:" (.getMessage e)))))

(defn ^:private prune-old-servers-async!
  "Runs `prune-old-servers!` off the startup path: listing processes takes
   a moment."
  []
  (future (prune-old-servers!)))

(defn ^:private install-binary!
  "Puts the `staged` binary at `target` without ever replacing an existing
   one, which a server may run: a hard link, else a move without
   REPLACE_EXISTING, both failing when `target` exists. The staged file is
   on the same file system, so `target` never holds a partial binary.
   Returns false when `target` existed already, e.g. installed by another
   project starting at the same time, and is kept."
  [^File staged ^File target]
  (Files/createDirectories (.toPath (.getParentFile target)) (into-array FileAttribute []))
  (try
    (try
      (Files/createLink (.toPath target) (.toPath staged))
      (catch FileAlreadyExistsException e
        (throw e))
      (catch UnsupportedOperationException _
        (Files/move (.toPath staged) (.toPath target) (into-array CopyOption [])))
      (catch IOException _
        ;; E.g. a file system without hard links.
        (Files/move (.toPath staged) (.toPath target) (into-array CopyOption []))))
    true
    (catch FileAlreadyExistsException _
      false)))

(defn ^:private fetch-artifact! [uri ^File dest]
  (with-open [in (io/input-stream uri)
              out (io/output-stream dest)]
    (io/copy in out)))

(defn ^:private download-server!
  "Downloads and installs server `latest-version` at its
   `config/versioned-server-path`, returning that path. Works in a stage
   directory of its own, so projects starting at once (IDE reopening them)
   don't overwrite each other's files."
  ^File [project indicator latest-version]
  (tasks/set-progress indicator "ECA: Downloading")
  (when-not (re-matches #"[0-9A-Za-z][0-9A-Za-z._+-]*" (str latest-version))
    (throw (IOException. (str "Unexpected ECA version: " latest-version))))
  (let [platform (os-name)
        arch (os-arch)
        artifact-name (get-in artifacts [platform arch])
        uri (format download-artifact-uri latest-version artifact-name)
        ^File target (config/versioned-server-path latest-version)
        plugin-path (.toPath ^File (config/plugin-path))
        _ (Files/createDirectories plugin-path (into-array FileAttribute []))
        stage (.toFile (Files/createTempDirectory plugin-path ".download-" (into-array FileAttribute [])))
        zip (io/file stage "eca.zip")
        staged (io/file stage (.getName target))]
    (logger/info "Downloading eca from" uri)
    (try
      ;; Download to disk first so the zip can be checksum-verified before
      ;; anything is extracted or installed.
      (fetch-artifact! uri zip)
      (when-let [expected (expected-sha256 uri)]
        (let [actual (sha256-hex zip)]
          (if (= expected actual)
            (logger/info "Checksum OK for" artifact-name)
            (throw (ex-info (format "Checksum mismatch for %s (expected %s, got %s), download is corrupted"
                                    artifact-name expected actual)
                            {:uri uri})))))
      (unzip-file zip staged)
      (doto staged
        (.setWritable true)
        (.setReadable true)
        (.setExecutable true))
      (if (install-binary! staged target)
        (logger/info "Installed eca to" (str target))
        (logger/info "eca" latest-version "was installed already, keeping it"))
      (spit (config/download-server-version-path) latest-version)
      (db/assoc-in project [:downloaded-server-path] (.getCanonicalPath target))
      (prune-old-servers-async!)
      target
      (finally
        (delete-tree! stage)))))

(defn ^:private download-or-use-existing!
  "Runs download-server!, degrading gracefully on environmental IO failures
   (offline, proxy issues, or a release published seconds ago whose artifacts
   are still uploading): falls back to the installed binary when one exists.
   Logs warnings, never Logger.error -- JetBrains' marketplace plugin checker
   fails any plugin that logs an error during startup and none of these
   conditions are plugin bugs. Returns the binary to start, or nil."
  ^File [project indicator latest-version]
  (try
    (download-server! project indicator latest-version)
    (catch IOException e
      (logger/warn (str "Could not download ECA " latest-version ": " (.getMessage e)))
      (if-let [installed (config/installed-server-path)]
        (do
          (logger/info "Using previously downloaded ECA server" (str installed))
          (notification/show-notification! {:project project
                                            :type :warning
                                            :title "ECA download failed"
                                            :message (str "Could not download ECA " latest-version
                                                          ", using the previously downloaded version instead: "
                                                          (.getMessage e))})
          installed)
        (do
          (notification/show-notification! {:project project
                                            :type :error
                                            :title "ECA download error"
                                            :message (str "Could not download ECA " latest-version ": "
                                                          (.getMessage e))})
          nil)))))

(def ^:private initialize-timeout-ms 60000)

(defn ^:private process-exit-code [process]
  (try
    (.exitValue ^Process (:proc process))
    (catch Exception _ nil)))

(defn ^:private invalidate-downloaded-server!
  "Deletes the version marker so the next start re-downloads, and the
   `server-path` binary that proved unusable at runtime (e.g. SIGKILLed by
   macOS for a broken code signature): its version directory, as installs
   never replace an existing one, or the legacy binary. Retrying the same
   file would fail identically forever. Keeps it while a process runs it:
   another project's server, so it isn't broken, and deleting it would cost
   that server its file access on macOS (eca-emacs#355)."
  [server-path]
  (io/delete-file (config/download-server-version-path) true)
  (try
    (let [^File binary (io/file server-path)
          dir (.getParentFile binary)
          versioned? (= (some-> dir .getParentFile .getCanonicalPath)
                        (.getCanonicalPath (config/server-versions-path)))
          ^File target (if versioned? dir binary)]
      (when (.exists target)
        (if (runs? (running-processes) target)
          (logger/info "Keeping ECA server" (str target) "another process runs")
          (delete-tree! target))))
    (catch Exception e
      (logger/warn "Could not delete unusable ECA server:" (.getMessage e)))))

(defn ^:private on-initialized [result project]
  ;; Merge on top of the existing session map instead of replacing it
  ;; wholesale -- a wholesale replace silently wipes any keys populated
  ;; before `initialized` completes (notably `:mcp-servers`, which
  ;; `webview.clj`'s tool-server-updated defmethod fills in from
  ;; reactive `tool/serverUpdated` notifications that can race ahead of
  ;; this callback). Wiping that map then leaves the Settings -> MCPs
  ;; tab empty after webview/ready replay until the next notification
  ;; arrives. Closes #22.
  (db/update-in project [:session]
                #(merge % {:models (:models result)
                           :chat-agents (:chat-agents result)
                           :chat-selected-agent (:chat-default-agent result)
                           :chat-selected-model (:chat-default-model result)
                           :welcome-message (:chat-welcome-message result)})))

(defn ^:private env []
  (let [env (EnvironmentUtil/getEnvironmentMap)
        ;; We get env from logged user shell
        shell-env (try
                    (let [{:keys [out]} (p/shell {:out :string}
                                                 (or (get env "SHELL") "bash") "--login" "-i" "-c" "env")]
                      (->> (string/split-lines out)
                           (map #(string/split % #"=" 2))
                           (filter #(= 2 (count %)))
                           (map (fn [[k v]] [k v]))
                           (into {})))
                    (catch Exception e
                      (logger/warn "Could not get user shell env: " (.getMessage e))
                      nil))]
    (merge {}
           (EnvironmentUtil/getEnvironmentMap)
           shell-env)))

(defn ^:private spawn-server! [^Project project indicator server-path]
  (tasks/set-progress indicator "ECA: Starting...")
  (let [server-args (or (some-> (db/get-in project [:settings :server-args])
                                (string/split #" "))
                        [])
        env (env)
        command (concat [server-path "server"] server-args)
        _ (logger/info "Spawning server:" (string/join " " command) "with env" env)
        _ (log-store/append! project {:source :server
                                      :text (str "Spawning ECA server: "
                                                 (string/join " " command))})
        process (p/process command
                           {:dir (.getBasePath project)
                            :env env})
        ;; TODO pass trace-level
        client (api/client (:in process) (:out process) nil)]
    (db/assoc-in project [:server-process] process)
    (future
      (try
        (with-open [r (io/reader (:err process))]
          (doseq [line (line-seq r)]
            ;; Dual sink: the legacy `:server-stderr-string` surface
            ;; powers the existing "ECA: Show server logs" editor
            ;; buffer (server_logs.clj); the new log-store feeds the
            ;; webview's Settings → Logs tab with structured entries.
            (db/update-in project [:server-stderr-string] #(str % line "\n"))
            (log-store/append! project {:source :server :text line})
            (doseq [on-stderr-log-updated-fn (vals (db/get-in project [:on-stderr-log-updated-fns]))]
              (on-stderr-log-updated-fn))
            (logger/info "stderr:" line)))
        (catch Throwable e
          (logger/error "Error reading ECA process err: " e)
          ;; Swallow errors while reading stderr to avoid interfering with startup
          )))

    (api/start-client! client {:progress-indicator indicator
                               :project project})

    (tasks/set-progress indicator "ECA: Initializing...")
    (let [request-initiatilize (api/request! client [:initialize
                                                     {:initialization-options (db/get-in project [:settings])
                                                      :client-info {:name "IntelliJ"
                                                                    :version (str (.getBuild (ApplicationInfo/getInstance)))}
                                                      :capabilities client-capabilities
                                                      :workspace-folders [{:name (.getName project)
                                                                           :uri (str (.toURI (io/file (.getBasePath project))))}]}])
          custom-server? (some? (db/get-in project [:settings :server-path]))
          max-tries (quot initialize-timeout-ms 500)]
      (loop [count 0]
        (Thread/sleep 500)
        (cond
          ;; Checked before `realized?`: a response followed by process death
          ;; must not count as a healthy start, and the old realized+alive
          ;; check looped forever in that state.
          (not (p/alive? process))
          (let [exit-code (process-exit-code process)]
            (when (and (identical? :macos (os-name))
                       (= 137 exit-code)
                       (not custom-server?))
              ;; SIGKILL on macOS is the fingerprint of a binary failing
              ;; code-signature validation (e.g. corrupted download).
              (logger/info "Server SIGKILLed, invalidating downloaded server so the next start re-downloads it")
              (invalidate-downloaded-server! server-path))
            (notification/show-notification! {:project project
                                              :type :error
                                              :title "ECA process error"
                                              :message (str "Server exited during startup (exit code " exit-code "). "
                                                            "Check server logs via 'ECA: Show server logs' action")})
            false)

          (realized? request-initiatilize)
          (do (api/notify! client [:initialized {}])
              (db/assoc-in project [:client] client)
              (on-initialized (deref request-initiatilize) project)
              true)

          (>= count max-tries)
          (do (p/destroy process)
              (notification/show-notification! {:project project
                                                :type :error
                                                :title "ECA initialize timeout"
                                                :message (str "Server did not answer initialize within "
                                                              (quot initialize-timeout-ms 1000)
                                                              "s. Check server logs via 'ECA: Show server logs' action")})
              false)

          :else
          (do
            (logger/info "Checking if server initialized, try number:" count)
            (recur (inc count))))))))

(defn start! [^Project project]
  (if (contains? #{:starting :running} (db/get-in project [:status]))
    (logger/info "ECA server already starting/running, ignoring start request")
    (do
      (db/assoc-in project [:status] :starting)
      (broadcast-status! project :starting)
      (tasks/run-background-task!
       project
       "ECA startup"
       (fn [indicator]
         (ClojureClassLoader/bind)
         (let [;; The current version's binary, else the legacy single one,
               ;; which keeps starting while it is the only one installed
               ;; (offline, or up to date): no re-download just to migrate.
               installed-path (config/installed-server-path)
               latest-version* (delay (latest-version!))
               custom-server-path (db/get-in project [:settings :server-path])
               started? (try
                          (cond
                            custom-server-path
                            (spawn-server! project indicator custom-server-path)

                            (and installed-path
                                 (or (not @latest-version*) ;; on network connection issues we use any downloaded server
                                     (= (or (config/current-server-version) :error-checking-local-version)
                                        @latest-version*)))
                            (spawn-server! project indicator installed-path)

                            @latest-version*
                            (if-let [server-path (download-or-use-existing! project indicator @latest-version*)]
                              (spawn-server! project indicator server-path)
                              false)

                            :else
                            (do (notification/show-notification! {:project project
                                                                  :type :error
                                                                  :title "ECA download error"
                                                                  :message "There is no server downloaded and there was a network issue trying to download the latest server"})
                                false))
                          (catch Exception e
                            ;; IO failures are environmental (network, disk), not plugin
                            ;; bugs: warn so JetBrains' plugin checker (which fails
                            ;; plugins on any logged error) stays green; the user is
                            ;; informed via the notification either way.
                            (if (instance? IOException e)
                              (logger/warn (str "Could not start ECA server: " (.getMessage e)))
                              (logger/error "Error starting ECA server:" e))
                            (notification/show-notification! {:project project
                                                              :type :error
                                                              :title "ECA start error"
                                                              :message (or (ex-message e) (str e))})
                            false))]
           ;; Other projects' servers may have moved to a newer version since
           ;; the last install, leaving older versions unused.
           (when-not custom-server-path
             (prune-old-servers-async!))
           (if started?
             (do
               (db/assoc-in project [:status] :running)
               (broadcast-status! project :running)
               ;; For race conditions when server starts too fast
               ;; and other places that listen didn't setup yet
               (future
                 (Thread/sleep 1000)
                 (broadcast-status! project :running))
               (logger/info "Initialized ECA"))
             ;; Status must reflect reality: the old code broadcast :running
             ;; unconditionally, showing a healthy UI over a dead server.
             (do
               (db/assoc-in project [:status] :failed)
               (broadcast-status! project :failed))))))))
  true)

(defn shutdown! [^Project project]
  ;; Deliberately not gated on :running: a stuck-starting or failed server
  ;; must still be stoppable (the old api/connected-client gate made
  ;; stop/restart a no-op exactly when users needed it, and the restart
  ;; action then spawned a second process next to the orphan).
  (when-let [client (db/get-in project [:client])]
    (try
      ;; Bounded graceful shutdown: a dead server never answers and an
      ;; unbounded deref would hang the restart action forever.
      (when (identical? ::timeout (deref (api/request! client [:shutdown {}]) 3000 ::timeout))
        (logger/warn "Timed out waiting for server shutdown response"))
      (api/notify! client [:exit {}])
      (catch Exception e
        (logger/warn "Error requesting server shutdown:" (.getMessage e)))))
  (clean-up-server project))

(defn status [^Project project]
  (db/get-in project [:status]))
