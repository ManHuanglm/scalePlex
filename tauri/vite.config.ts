import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// Tauri v2 要求固定 dev 端口且不清屏
export default defineConfig({
  plugins: [react()],
  clearScreen: false,
  server: {
    port: 5173,
    strictPort: true,
    host: "127.0.0.1",
  },
  build: {
    target: "es2021",
    outDir: "dist",
  },
});
