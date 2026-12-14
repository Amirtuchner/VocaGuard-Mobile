import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// Build output goes straight to ../static, which app.py serves.
export default defineConfig({
  plugins: [react()],
  build: { outDir: "../static", emptyOutDir: true },
  server: { proxy: { "/api": "http://127.0.0.1:8100" } },
});
