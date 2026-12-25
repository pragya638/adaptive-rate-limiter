import {
  Activity,
  Gauge,
  LayoutDashboard,
  ServerCog,
  ShieldAlert,
  type LucideIcon,
} from "lucide-react";

export interface NavItem {
  label: string;
  path: string;
  icon: LucideIcon;
  description: string;
}

export interface NavGroup {
  label: string;
  items: NavItem[];
}

export const navigationGroups: NavGroup[] = [
  {
    label: "Monitor",
    items: [
      {
        label: "Overview",
        path: "/overview",
        icon: LayoutDashboard,
        description: "Operational snapshot",
      },
      {
        label: "Live Traffic",
        path: "/live-traffic",
        icon: Activity,
        description: "Rates, windows and outcomes",
      },
      {
        label: "Anomaly Detection",
        path: "/anomaly-detection",
        icon: ShieldAlert,
        description: "Isolation Forest assessments",
      },
    ],
  },
  {
    label: "APIs",
    items: [
      {
        label: "API Activity",
        path: "/api-activity",
        icon: Gauge,
        description: "Real gateway request log",
      },
      {
        label: "API Services",
        path: "/api-services",
        icon: ServerCog,
        description: "Observed targets and endpoints",
      },
    ],
  },
];

export const pageMeta: Record<string, { title: string; section: string }> = {
  "/overview": { title: "Overview", section: "Monitor" },
  "/live-traffic": { title: "Live Traffic", section: "Monitor" },
  "/anomaly-detection": { title: "Anomaly Detection", section: "Monitor" },
  "/api-activity": { title: "API Activity", section: "APIs" },
  "/api-services": { title: "API Services", section: "APIs" },
};
