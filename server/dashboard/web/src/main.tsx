import { StrictMode, useCallback, useEffect, useMemo, useState } from "react";
import { createRoot } from "react-dom/client";
import "./styles.css";
import { get, post, type Me } from "./api";
import { I18n, makeT, type Lang } from "./i18n";
import Login from "./pages/Login";
import Shell from "./pages/Shell";

function initialLang(): Lang {
  const q = new URLSearchParams(location.search).get("lang");
  if (q === "he" || q === "en") return q;
  try {
    const saved = localStorage.getItem("vg-lang");
    if (saved === "he" || saved === "en") return saved;
  } catch {
    /* storage blocked */
  }
  return navigator.language?.startsWith("he") ? "he" : "en";
}

function App() {
  const [lang, setLangState] = useState<Lang>(initialLang);
  const [me, setMe] = useState<Me | null | undefined>(undefined);

  const setLang = useCallback((l: Lang) => {
    setLangState(l);
    try {
      localStorage.setItem("vg-lang", l);
    } catch {
      /* storage blocked */
    }
  }, []);

  useEffect(() => {
    document.documentElement.lang = lang;
    document.documentElement.dir = lang === "he" ? "rtl" : "ltr";
  }, [lang]);

  const loadMe = useCallback(() => {
    get<Me>("/api/me").then(setMe, () => setMe(null));
  }, []);

  useEffect(() => {
    loadMe();
    const onOut = () => setMe(null);
    window.addEventListener("vg-signed-out", onOut);
    return () => window.removeEventListener("vg-signed-out", onOut);
  }, [loadMe]);

  const ctx = useMemo(() => ({ lang, t: makeT(lang), setLang }), [lang, setLang]);

  const signOut = async () => {
    await post("/api/logout").catch(() => {});
    setMe(null);
  };

  return (
    <I18n.Provider value={ctx}>
      {me === undefined ? null : me === null ? (
        <Login onSignedIn={loadMe} />
      ) : (
        <Shell me={me} onSignOut={signOut} onReload={loadMe} />
      )}
    </I18n.Provider>
  );
}

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
