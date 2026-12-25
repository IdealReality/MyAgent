import { createContext, useContext, useEffect, useState } from "react";

export type ThemeMode = "dark" | "light" | "system";
export type Theme = ThemeMode;
export type ColorTheme =
  | "default"
  | "aero"
  | "claude"
  | "t3-chat"
  | "mono"
  | "bubblegum"
  | "custom";

export const COLOR_THEMES: ColorTheme[] = [
  "default",
  "aero",
  "claude",
  "t3-chat",
  "mono",
  "bubblegum",
  "custom",
];

export const THEME_STORAGE_KEY = "vite-ui-theme";
export const COLOR_THEME_STORAGE_SUFFIX = "-color";
export const CUSTOM_THEME_LIGHT_STORAGE_SUFFIX = "-custom-light";
export const CUSTOM_THEME_DARK_STORAGE_SUFFIX = "-custom-dark";

/**
 * Applies the persisted color mode/theme before hydration so the first paint already
 * uses the user's choice (no light->dark / default->aero flash). Must stay in sync with
 * ThemeProvider's storage keys; `root.tsx` renders it inline in <head>.
 */
export function themeBootstrapScript(storageKey: string = THEME_STORAGE_KEY): string {
  return [
    "(function(){try{",
    "var r=document.documentElement;",
    `var m=localStorage.getItem(${JSON.stringify(storageKey)})||"system";`,
    'var d=m==="dark"||(m!=="light"&&window.matchMedia("(prefers-color-scheme: dark)").matches);',
    'r.classList.remove("light","dark");r.classList.add(d?"dark":"light");',
    `var c=localStorage.getItem(${JSON.stringify(storageKey + COLOR_THEME_STORAGE_SUFFIX)});`,
    "if(c){r.dataset.theme=c;}",
    "}catch(e){}})();",
  ].join("");
}

const CUSTOM_THEME_STYLE_ID = "rikkahub-custom-theme";

type ThemeProviderProps = {
  children: React.ReactNode;
  defaultTheme?: ThemeMode;
  defaultColorTheme?: ColorTheme;
  /**
   * Overriding this makes the pre-hydration restore in `root.tsx` stale: it calls
   * `themeBootstrapScript()` with no argument, which reads `THEME_STORAGE_KEY`.
   * Pass the same key there too if you ever customize it.
   */
  storageKey?: string;
};

export type CustomThemeCss = {
  light: string;
  dark: string;
};

type ThemeProviderState = {
  theme: ThemeMode;
  setTheme: (theme: ThemeMode) => void;
  colorTheme: ColorTheme;
  setColorTheme: (theme: ColorTheme) => void;
  customThemeCss: CustomThemeCss;
  setCustomThemeCss: (theme: CustomThemeCss) => void;
};

const initialState: ThemeProviderState = {
  theme: "system",
  colorTheme: "default",
  customThemeCss: {
    light: "",
    dark: "",
  },
  setTheme: () => null,
  setColorTheme: () => null,
  setCustomThemeCss: () => null,
};

const ThemeProviderContext = createContext<ThemeProviderState>(initialState);

function isThemeMode(value: string | null): value is ThemeMode {
  return value === "light" || value === "dark" || value === "system";
}

function isColorTheme(value: string | null): value is ColorTheme {
  return !!value && COLOR_THEMES.includes(value as ColorTheme);
}

function removeBlacklistedCss(value: string): string {
  return value
    .replace(/@theme\s+inline\s*\{[\s\S]*?\}/g, "")
    .replace(/(^|\n)\s*body\s*\{[\s\S]*?\}/g, "")
    .trim();
}

function scopeCustomThemeCss(value: string, mode: "light" | "dark"): string {
  const trimmed = value.trim();
  if (!trimmed) {
    return "";
  }

  const filtered = removeBlacklistedCss(trimmed);
  if (!filtered) {
    return "";
  }

  if (mode === "light") {
    const scoped = filtered.replace(
      /(^|\n)\s*:root(?!\.dark)(?!\[data-theme="custom"\])\s*\{/g,
      '$1:root[data-theme="custom"] {',
    );

    if (/:root\[data-theme="custom"\]\s*\{/.test(scoped)) {
      return scoped;
    }

    return `:root[data-theme="custom"] {\n${filtered}\n}`;
  }

  const scopedDarkRoot = filtered.replace(
    /(^|\n)\s*:root\.dark(?!\[data-theme="custom"\])\s*\{/g,
    '$1:root.dark[data-theme="custom"] {',
  );
  const scoped = scopedDarkRoot.replace(
    /(^|\n)\s*\.dark(?![a-zA-Z0-9_-])\s*\{/g,
    '$1:root.dark[data-theme="custom"] {',
  );

  if (/:root\.dark\[data-theme="custom"\]\s*\{/.test(scoped)) {
    return scoped;
  }

  return `:root.dark[data-theme="custom"] {\n${filtered}\n}`;
}

export function ThemeProvider({
  children,
  defaultTheme = "system",
  defaultColorTheme = "default",
  storageKey = THEME_STORAGE_KEY,
  ...props
}: ThemeProviderProps) {
  const colorThemeStorageKey = `${storageKey}${COLOR_THEME_STORAGE_SUFFIX}`;
  const customThemeLightStorageKey = `${storageKey}${CUSTOM_THEME_LIGHT_STORAGE_SUFFIX}`;
  const customThemeDarkStorageKey = `${storageKey}${CUSTOM_THEME_DARK_STORAGE_SUFFIX}`;

  const [theme, setTheme] = useState<ThemeMode>(() => {
    const stored = localStorage.getItem(storageKey);
    return isThemeMode(stored) ? stored : defaultTheme;
  });

  const [colorTheme, setColorTheme] = useState<ColorTheme>(() => {
    const stored = localStorage.getItem(colorThemeStorageKey);
    return isColorTheme(stored) ? stored : defaultColorTheme;
  });

  const [customThemeCss, setCustomThemeCss] = useState<CustomThemeCss>(() => ({
    light: localStorage.getItem(customThemeLightStorageKey) ?? "",
    dark: localStorage.getItem(customThemeDarkStorageKey) ?? "",
  }));

  useEffect(() => {
    const root = window.document.documentElement;
    const mediaQuery = window.matchMedia("(prefers-color-scheme: dark)");

    const applyMode = (mode: ThemeMode) => {
      root.classList.remove("light", "dark");

      if (mode === "system") {
        root.classList.add(mediaQuery.matches ? "dark" : "light");
        return;
      }

      root.classList.add(mode);
    };

    applyMode(theme);

    if (theme !== "system") {
      return;
    }

    const onSystemThemeChange = () => {
      applyMode("system");
    };

    mediaQuery.addEventListener("change", onSystemThemeChange);

    return () => {
      mediaQuery.removeEventListener("change", onSystemThemeChange);
    };
  }, [theme]);

  useEffect(() => {
    const root = window.document.documentElement;
    root.dataset.theme = colorTheme;
  }, [colorTheme]);

  useEffect(() => {
    const lightCss = scopeCustomThemeCss(customThemeCss.light, "light");
    const darkCss = scopeCustomThemeCss(customThemeCss.dark, "dark");
    const cssBlocks = [lightCss, darkCss].filter(Boolean).join("\n\n");

    const existingStyle = document.getElementById(CUSTOM_THEME_STYLE_ID);

    if (!cssBlocks) {
      existingStyle?.remove();
      return;
    }

    const styleElement = existingStyle ?? document.createElement("style");
    styleElement.id = CUSTOM_THEME_STYLE_ID;
    styleElement.textContent = cssBlocks;

    if (!existingStyle) {
      document.head.appendChild(styleElement);
    }
  }, [customThemeCss.dark, customThemeCss.light]);

  const value = {
    theme,
    colorTheme,
    customThemeCss,
    setTheme: (theme: ThemeMode) => {
      localStorage.setItem(storageKey, theme);
      setTheme(theme);
    },
    setColorTheme: (theme: ColorTheme) => {
      localStorage.setItem(colorThemeStorageKey, theme);
      setColorTheme(theme);
    },
    setCustomThemeCss: (themeCss: CustomThemeCss) => {
      localStorage.setItem(customThemeLightStorageKey, themeCss.light);
      localStorage.setItem(customThemeDarkStorageKey, themeCss.dark);
      setCustomThemeCss(themeCss);
    },
  };

  return (
    <ThemeProviderContext.Provider {...props} value={value}>
      {children}
    </ThemeProviderContext.Provider>
  );
}

export const useTheme = () => {
  const context = useContext(ThemeProviderContext);

  if (context === undefined) throw new Error("useTheme must be used within a ThemeProvider");

  return context;
};
