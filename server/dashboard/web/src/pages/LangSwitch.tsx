import { useI18n } from "../i18n";

export default function LangSwitch() {
  const { lang, setLang } = useI18n();
  return (
    <button className="btn small" onClick={() => setLang(lang === "he" ? "en" : "he")}
      aria-label={lang === "he" ? "Switch to English" : "מעבר לעברית"}>
      {lang === "he" ? "English" : "עברית"}
    </button>
  );
}
