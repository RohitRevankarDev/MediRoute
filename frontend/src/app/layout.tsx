import type { Metadata, Viewport } from "next";
import { Inter } from "next/font/google";
import { APP_NAME, DESCRIPTION, TAGLINE } from "@/lib/brand";
import "./globals.css";

const inter = Inter({ subsets: ["latin"], display: "swap", variable: "--font-inter" });

export const metadata: Metadata = {
  title: {
    default: `${APP_NAME} | Emergency dispatch`,
    template: `%s | ${APP_NAME}`,
  },
  description: `${TAGLINE} ${DESCRIPTION}`,
  applicationName: APP_NAME,
  manifest: "/manifest.webmanifest",
  icons: {
    icon: [{ url: "/icon-192.svg", type: "image/svg+xml" }],
    apple: [{ url: "/icon-192.svg", type: "image/svg+xml" }],
  },
};

export const viewport: Viewport = {
  themeColor: "#0b6651",
  width: "device-width",
  initialScale: 1,
};

const DEMO_MODE = process.env.NEXT_PUBLIC_DEMO_MODE === "true";

export default function RootLayout({ children }: Readonly<{ children: React.ReactNode }>) {
  return (
    <html lang="en">
      <body className={`${inter.variable}${DEMO_MODE ? " has-demo-banner" : ""}`}>
        {DEMO_MODE && (
          <aside className="demo-sandbox-banner" role="note">
            DEMO PROTOTYPE · Simulated Dispatch Only — No real hospitals, ambulances, or 108 are contacted.
          </aside>
        )}
        {children}
      </body>
    </html>
  );
}
