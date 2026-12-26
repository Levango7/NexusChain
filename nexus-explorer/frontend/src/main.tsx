import React from "react";
import ReactDOM from "react-dom/client";
import App from "./App";
import { AuthProvider } from "./auth/AuthContext";
import { initializeTheme } from "./hooks/useTheme";
import "./i18n";
import "./index.css";

// 在首屏渲染前应用已保存/系统主题，保证深链与刷新不丢亮色主题。
initializeTheme();

const rootElement = document.getElementById("root");
if (!rootElement) {
  throw new Error("Root element #root not found in document");
}

ReactDOM.createRoot(rootElement).render(
  <React.StrictMode>
    <AuthProvider>
      <App />
    </AuthProvider>
  </React.StrictMode>,
);
