import { Navigate, Route, Routes } from "react-router-dom";

import { AppShell } from "./components/layout/AppShell";
import { ApiActivityPage } from "./pages/ApiActivityPage";
import { ApiServicesPage } from "./pages/ApiServicesPage";
import { AnomaliesPage } from "./pages/AnomaliesPage";
import { NotFoundPage } from "./pages/NotFoundPage";
import { OverviewPage } from "./pages/OverviewPage";
import { TrafficPage } from "./pages/TrafficPage";

export default function App() {
  return (
    <Routes>
      <Route element={<AppShell />}>
        <Route index element={<Navigate to="/overview" replace />} />
        <Route path="/overview" element={<OverviewPage />} />
        <Route path="/live-traffic" element={<TrafficPage />} />
        <Route path="/anomaly-detection" element={<AnomaliesPage />} />
        <Route path="/api-activity" element={<ApiActivityPage />} />
        <Route path="/api-services" element={<ApiServicesPage />} />
        <Route path="/traffic" element={<Navigate to="/live-traffic" replace />} />
        <Route path="/anomalies" element={<Navigate to="/anomaly-detection" replace />} />
        <Route path="/rate-limiting" element={<Navigate to="/overview" replace />} />
        <Route path="/decisions" element={<Navigate to="/anomaly-detection" replace />} />
        <Route path="/system-status" element={<Navigate to="/overview" replace />} />
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
