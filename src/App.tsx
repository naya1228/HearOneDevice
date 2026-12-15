import { useEffect, useState } from "react";
import "./App.css";
import { invoke } from "@tauri-apps/api/core";
import type { CodecInfo } from "./components/CodecSelect";
import type { LayoutProps, Status } from "./layouts/LayoutProps";
import PortraitLayout from "./layouts/PortraitLayout";
import LandscapeLayout from "./layouts/LandscapeLayout";
import TinyLayout from "./layouts/TinyLayout";
import { useUpdate } from "./useUpdate";

const STATUS_REFRESH_MS = 1000;
const TINY_QUERY = "(max-height: 219px), (max-width: 279px)";
const PORTRAIT_QUERY = "(orientation: portrait)";

type LayoutMode = "tiny" | "portrait" | "landscape";

function readLayoutMode(): LayoutMode {
  if (window.matchMedia(TINY_QUERY).matches) return "tiny";
  if (window.matchMedia(PORTRAIT_QUERY).matches) return "portrait";
  return "landscape";
}

function useLayoutMode(): LayoutMode {
  const [mode, setMode] = useState<LayoutMode>(readLayoutMode);
  useEffect(() => {
    const tiny = window.matchMedia(TINY_QUERY);
    const portrait = window.matchMedia(PORTRAIT_QUERY);
    const onChange = () => setMode(readLayoutMode());
    tiny.addEventListener("change", onChange);
    portrait.addEventListener("change", onChange);
    return () => {
      tiny.removeEventListener("change", onChange);
      portrait.removeEventListener("change", onChange);
    };
  }, []);
  return mode;
}

// docs/FEATURES.md: PC 화면
function App() {
  const [status, setStatus] = useState<Status>({ running: false, listeners: 0, link: "", name: "", codec: 0 });
  const [codecs, setCodecs] = useState<CodecInfo[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const update = useUpdate();
  const mode = useLayoutMode();

  useEffect(() => {
    let cancelled = false;
    invoke<CodecInfo[]>("codecs")
      .then((list) => {
        if (!cancelled) setCodecs(list);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const poll = () => {
      invoke<Status>("sharing_status")
        .then((next) => {
          if (!cancelled) setStatus(next);
        })
        .catch(() => {})
        .finally(() => {
          if (!cancelled) timer = setTimeout(poll, STATUS_REFRESH_MS);
        });
    };
    poll();
    return () => {
      cancelled = true;
      if (timer !== undefined) clearTimeout(timer);
    };
  }, []);

  const toggle = async () => {
    if (busy || update.installing) return;
    setError("");
    setBusy(true);
    try {
      await invoke(status.running ? "stop_sharing" : "start_sharing");
      setStatus(await invoke<Status>("sharing_status"));
    } catch (e) {
      setError(String(e));
    } finally {
      setBusy(false);
    }
  };

  const changeCodec = async (id: number) => {
    setError("");
    try {
      await invoke("set_codec", { id });
      setStatus(await invoke<Status>("sharing_status"));
    } catch (e) {
      setError(String(e));
    }
  };

  const props: LayoutProps = {
    status,
    codecs,
    busy: busy || update.installing,
    error,
    onToggle: toggle,
    onCodecChange: changeCodec,
    update,
  };
  if (mode === "tiny") return <TinyLayout {...props} />;
  if (mode === "portrait") return <PortraitLayout {...props} />;
  return <LandscapeLayout {...props} />;
}

export default App;
