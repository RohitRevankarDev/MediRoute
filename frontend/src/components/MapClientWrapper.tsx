"use client";

import dynamic from "next/dynamic";
import type { ComponentProps } from "react";
import { useEffect, useState } from "react";

function MapLoadingFallback() {
  const [timedOut, setTimedOut] = useState(false);

  useEffect(() => {
    const timer = window.setTimeout(() => setTimedOut(true), 12_000);
    return () => window.clearTimeout(timer);
  }, []);

  if (timedOut) {
    return (
      <div className="map-loading map-loading-error" role="alert">
        <span>The interactive map is taking too long to load. Check your connection and retry.</span>
        <button type="button" className="button button-outline button-small" onClick={() => window.location.reload()}>
          Retry map
        </button>
      </div>
    );
  }

  return (
    <div className="map-loading" role="status" aria-label="Loading city map">
      <span className="map-loading-pulse" />
      <span>Preparing the live city map…</span>
    </div>
  );
}

const CityMap = dynamic(() => import("@/components/CityMap"), {
  ssr: false,
  loading: MapLoadingFallback,
});

export default function MapClientWrapper(props: ComponentProps<typeof CityMap>) {
  return <CityMap {...props} />;
}
