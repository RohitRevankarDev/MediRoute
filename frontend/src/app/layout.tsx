import type { Metadata, Viewport } from "next";
import { APP_NAME, DESCRIPTION, TAGLINE } from "@/lib/brand";
import "./globals.css";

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
      <body className={DEMO_MODE ? "has-demo-banner" : undefined}>
        {DEMO_MODE && (
          <aside className="demo-sandbox-banner" role="note">
            DEMO · Simulated dispatch only. No real emergency calls are placed.
          </aside>
        )}
        {children}
      </body>
    </html>
  );
}
