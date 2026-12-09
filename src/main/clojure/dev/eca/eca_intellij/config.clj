(ns dev.eca.eca-intellij.config
  (:require
   [clojure.java.io :as io]
   [clojure.string :as string])
  (:import
   [com.intellij.openapi.project Project]
   [java.io File]))

(set! *warn-on-reflection* true)

(defn ^:private plugin-path* ^File []
  (io/file (com.intellij.openapi.application.PathManager/getPluginsPath) "eca-intellij"))

(defn dev? []
  (boolean (io/resource "is-dev" (.getClassLoader clojure.lang.Symbol))))

(defn ^:private windows? []
  (-> (System/getProperty "os.name" "")
      string/lower-case
      (string/includes? "win")))

(def plugin-path (memoize plugin-path*))

(defn ^:private server-binary-name []
  (if (windows?) "eca.exe" "eca"))

(defn download-server-path
  "Where the server binary got installed before each version had its own
   directory (see `versioned-server-path`). Servers started by older plugin
   versions may still run it, and it is still used while it is the only
   installed binary."
  ^File []
  (io/file (plugin-path) (server-binary-name)))

(defn download-server-version-path
  "File holding the current installed server version, written only after
   that version got installed."
  ^File []
  (io/file (plugin-path) "eca-version"))

(defn server-versions-path
  "Directory with a subdirectory per installed server version."
  ^File []
  (io/file (plugin-path) "versions"))

(defn versioned-server-path
  "Where the server binary of `version` gets installed: in its own
   directory, so installing another version never replaces nor deletes the
   binary the servers of other projects run (on macOS a process running a
   deleted binary loses file access, eca-emacs#355)."
  ^File [version]
  (io/file (server-versions-path) (str version) (server-binary-name)))

(defn current-server-version
  "The version in `download-server-version-path`, or nil."
  []
  (try
    (some-> (slurp (download-server-version-path)) string/trim not-empty)
    (catch Exception _ nil)))

(defn installed-server-path
  "The installed server binary to start, or nil: that of the current
   version, else the legacy `download-server-path` one."
  ^File []
  (let [versioned (some-> (current-server-version) versioned-server-path)
        legacy (download-server-path)]
    (cond
      (and versioned (.exists ^File versioned)) versioned
      (.exists legacy) legacy)))

(defn project-cache-path ^File [^Project project]
  (io/file (plugin-path) "cache" (.getName project)))
