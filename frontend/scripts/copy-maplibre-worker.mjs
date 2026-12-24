import { access, copyFile, mkdir } from "node:fs/promises";
import { constants } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const scriptDirectory = dirname(fileURLToPath(import.meta.url));
const projectDirectory = join(scriptDirectory, "..");
const distributionDirectory = join(projectDirectory, "node_modules", "maplibre-gl", "dist");
const destinationDirectory = join(projectDirectory, "public", "maplibre");
const workerFiles = ["maplibre-gl-worker.mjs", "maplibre-gl-shared.mjs"];

await mkdir(destinationDirectory, { recursive: true });

for (const fileName of workerFiles) {
  const source = join(distributionDirectory, fileName);
  const destination = join(destinationDirectory, fileName);
  try {
    await access(source, constants.R_OK);
  } catch (error) {
    if (fileName === workerFiles[0]) {
      throw new Error(`MapLibre worker file was not found at ${source}`, { cause: error });
    }
    continue;
  }
  await copyFile(source, destination);
}
