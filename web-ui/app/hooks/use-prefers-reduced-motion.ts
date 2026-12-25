import * as React from "react";

/**
 * Tracks the OS "reduce motion" preference.
 *
 * Starts as `false` so SSR and the first client render agree, then syncs after mount.
 * Used to switch off decorative markdown animation and long transitions.
 */
export function usePrefersReducedMotion(): boolean {
  const [prefersReducedMotion, setPrefersReducedMotion] = React.useState(false);

  React.useEffect(() => {
    const query = window.matchMedia("(prefers-reduced-motion: reduce)");
    const update = () => {
      setPrefersReducedMotion(query.matches);
    };

    update();
    query.addEventListener("change", update);
    return () => {
      query.removeEventListener("change", update);
    };
  }, []);

  return prefersReducedMotion;
}
