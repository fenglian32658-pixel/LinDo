import React from "react";
import ReactDOM from "react-dom/client";
import "./styles/app.css";
import { App } from "./App";
import { DESKTOP_APP_VERSION, installGlobalDiagHooks } from "./lib/diagnostics";

installGlobalDiagHooks(DESKTOP_APP_VERSION);
ReactDOM.createRoot(document.getElementById("root") as HTMLElement).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>
);
