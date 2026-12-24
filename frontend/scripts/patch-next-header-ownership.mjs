import { readdir, readFile, writeFile } from "node:fs/promises";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const projectRoot = dirname(dirname(fileURLToPath(import.meta.url)));
const nextDist = join(projectRoot, "node_modules", "next", "dist");
const targetDirectories = [
  join(nextDist, "server", "api-utils"),
  join(nextDist, "esm", "server", "api-utils"),
  join(nextDist, "compiled", "next-server"),
];

async function findJavaScriptFiles(directory) {
  const entries = await readdir(directory, { withFileTypes: true });
  const nestedFiles = await Promise.all(
    entries.map((entry) => {
      const entryPath = join(directory, entry.name);
      if (entry.isDirectory()) return findJavaScriptFiles(entryPath);
      return entry.isFile() && /\.(?:c|m)?js$/.test(entry.name) ? [entryPath] : [];
    }),
  );
  return nestedFiles.flat();
}

let patchedFiles = 0;
for (const directory of targetDirectories) {
  const files = await findJavaScriptFiles(directory);
  for (const file of files) {
    const source = await readFile(file, "utf8");
    const patched = source
      .replace(
        /\b(rawHeaders|headers)\.hasOwnProperty\(/g,
        "Object.prototype.hasOwnProperty.call($1, ",
      )
      .replace(
        /(revalidateOnlyGenerated:\s*)([A-Za-z_$][\w$]*)\.hasOwnProperty\(([^)]*)\)/g,
        "$1Object.prototype.hasOwnProperty.call($2, $3)",
      );
    if (patched !== source) {
      await writeFile(file, patched);
      patchedFiles += 1;
    }
  }
}

console.log(
  patchedFiles > 0
    ? `Patched unsafe Next.js header ownership checks in ${patchedFiles} file(s).`
    : "Next.js header ownership checks are already safe.",
);
