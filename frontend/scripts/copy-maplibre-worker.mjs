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
    throw new Error(`Required MapLibre worker asset was not found at ${source}`, { cause: error });
  }
  await copyFile(source, destination);
}
