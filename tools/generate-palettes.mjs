import { readFileSync, writeFileSync } from "node:fs";
import { Hct, SchemeContent } from "@material/material-color-utilities";

// 炽橙取自应用图标，其余取迁移前浅色主色，以延续用户保存的色板。
const seeds = {
  Ember: 0xffef490a, Indigo: 0xff00639a, Azure: 0xff00696f,
  Violet: 0xff744d99, Coral: 0xffa73823, Graphite: 0xff566067,
};

// 状态色取 DESIGN.md §1.4 中未调和的绿色和琥珀色，运行时跟随实际主色调和。
const statusSeeds = { SuccessSeed: 0xff2e6b4f, WarningSeed: 0xff8a5a16 };

// 按 DESIGN.md §1.2 与 Compose 的标准明度取值，保留低饱和石墨。
function colorsFor(seed, dark) {
  const {
    primaryPalette: primary, secondaryPalette: secondary, tertiaryPalette: tertiary,
    neutralPalette: neutral, neutralVariantPalette: variant, errorPalette: error,
  } = new SchemeContent(Hct.fromInt(seed), dark, 0);
  const tone = (palette, light, night) => palette.tone(dark ? night : light);
  const accent = (name, title, palette) => ({
    [name]: tone(palette, 40, 80), ["on" + title]: tone(palette, 100, 20),
    [name + "Container"]: tone(palette, 90, 30), ["on" + title + "Container"]: tone(palette, 10, 90),
  });
  const fixed = (name, title, palette) => ({
    [name + "Fixed"]: palette.tone(90), [name + "FixedDim"]: palette.tone(80),
    ["on" + title + "Fixed"]: palette.tone(10), ["on" + title + "FixedVariant"]: palette.tone(30),
  });
  return {
    ...accent("primary", "Primary", primary),
    ...accent("secondary", "Secondary", secondary),
    ...accent("tertiary", "Tertiary", tertiary),
    ...accent("error", "Error", error),
    background: tone(neutral, 98, 6), onBackground: tone(neutral, 10, 90),
    surface: tone(neutral, 98, 6), onSurface: tone(neutral, 10, 90),
    surfaceVariant: tone(variant, 90, 30), onSurfaceVariant: tone(variant, 30, 80),
    surfaceTint: tone(primary, 40, 80), inversePrimary: tone(primary, 80, 40),
    inverseSurface: tone(neutral, 20, 90), inverseOnSurface: tone(neutral, 95, 20),
    outline: tone(variant, 50, 60), outlineVariant: tone(variant, 80, 30),
    surfaceDim: tone(neutral, 87, 6), surfaceBright: tone(neutral, 98, 24),
    surfaceContainerLowest: tone(neutral, 100, 4), surfaceContainerLow: tone(neutral, 96, 10),
    surfaceContainer: tone(neutral, 94, 12), surfaceContainerHigh: tone(neutral, 92, 17),
    surfaceContainerHighest: tone(neutral, 90, 22), scrim: neutral.tone(0),
    ...fixed("primary", "Primary", primary),
    ...fixed("secondary", "Secondary", secondary),
    ...fixed("tertiary", "Tertiary", tertiary),
  };
}

function color(argb) {
  return `Color(0x${argb.toString(16).toUpperCase()})`;
}

function scheme(name, seed, dark) {
  const args = Object.entries(colorsFor(seed, dark)).map(([role, argb]) =>
    `${role} = ${color(argb)},`,
  );
  const lines = [`internal val ${name}${dark ? "Dark" : "Light"} = ColorScheme(`];
  for (let i = 0; i < args.length; i += 2) {
    lines.push("    " + args.slice(i, i + 2).join(" "));
  }
  return [...lines, ")"].join("\n");
}

const destination = new URL(
  "../apps/android/design-system/src/main/kotlin/com/openandroidintelligence/conversation/theme/GeneratedPalettes.kt",
  import.meta.url,
);
const source = [
  "package com.openandroidintelligence.conversation.theme",
  "import androidx.compose.material3.ColorScheme\nimport androidx.compose.ui.graphics.Color",
  "// 由官方 Material Color Utilities 生成，修改种子后请运行 node --import tsx tools/generate-palettes.mjs。",
  ...Object.entries(statusSeeds).map(([name, argb]) => `internal val ${name} = ${color(argb)}`),
  ...Object.entries(seeds).flatMap(([name, seed]) => [scheme(name, seed, false), scheme(name, seed, true)]),
].join("\n\n") + "\n";

if (process.argv.includes("--check")) {
  if (readFileSync(destination, "utf8") !== source) {
    throw new Error("预设色板不一致，请运行 node --import tsx tools/generate-palettes.mjs");
  }
} else {
  writeFileSync(destination, source);
}
