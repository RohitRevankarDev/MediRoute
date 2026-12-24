import type { UnitClass } from "@/lib/types";

export interface DriverProfile {
  name: string;
  vehicleNumber: string;
  badge: string;
  phone: string;
  languages: string;
  experienceYears: number;
  unitType: "ALS" | "BLS" | "Courier";
}

type UnitIdentity = {
  id?: number;
  callSign: string;
  unitClass?: UnitClass;
};

const profiles: Record<UnitClass, Omit<DriverProfile, "unitType">[]> = {
  ALS_AMB: [
    { name: "Prithviraj", vehicleNumber: "DL 01 GZ 2841", badge: "EMT-014", phone: "+91 00000 00001", languages: "Hindi · English", experienceYears: 6 },
    { name: "Meera", vehicleNumber: "DL 01 GZ 2842", badge: "Paramedic-022", phone: "+91 00000 00002", languages: "Hindi · English · Punjabi", experienceYears: 8 },
    { name: "Arjun", vehicleNumber: "DL 01 GZ 2843", badge: "EMT-031", phone: "+91 00000 00003", languages: "Hindi · English", experienceYears: 5 },
    { name: "Nisha", vehicleNumber: "DL 01 GZ 2844", badge: "Paramedic-036", phone: "+91 00000 00009", languages: "Hindi · English", experienceYears: 9 },
    { name: "Vikram", vehicleNumber: "DL 01 GZ 2845", badge: "EMT-043", phone: "+91 00000 00010", languages: "Hindi · English · Punjabi", experienceYears: 7 },
    { name: "Farah", vehicleNumber: "DL 01 GZ 2846", badge: "Paramedic-055", phone: "+91 00000 00011", languages: "Hindi · Urdu · English", experienceYears: 10 },
  ],
  BLS_AMB: [
    { name: "Ravi", vehicleNumber: "DL 01 BZ 3911", badge: "EMT-041", phone: "+91 00000 00004", languages: "Hindi · English", experienceYears: 4 },
    { name: "Kavita", vehicleNumber: "DL 01 BZ 3912", badge: "EMT-047", phone: "+91 00000 00005", languages: "Hindi · English · Punjabi", experienceYears: 7 },
    { name: "Imran", vehicleNumber: "DL 01 BZ 3913", badge: "EMT-052", phone: "+91 00000 00006", languages: "Hindi · Urdu · English", experienceYears: 5 },
    { name: "Deepak", vehicleNumber: "DL 01 BZ 3914", badge: "EMT-061", phone: "+91 00000 00012", languages: "Hindi · English", experienceYears: 6 },
    { name: "Pooja", vehicleNumber: "DL 01 BZ 3915", badge: "EMT-068", phone: "+91 00000 00013", languages: "Hindi · English · Punjabi", experienceYears: 8 },
    { name: "Aman", vehicleNumber: "DL 01 BZ 3916", badge: "EMT-073", phone: "+91 00000 00014", languages: "Hindi · Urdu · English", experienceYears: 4 },
  ],
  MED_COURIER: [
    { name: "Sandeep", vehicleNumber: "DL 01 MC 6101", badge: "Courier-008", phone: "+91 00000 00007", languages: "Hindi · English", experienceYears: 3 },
    { name: "Anjali", vehicleNumber: "DL 01 MC 6102", badge: "Courier-011", phone: "+91 00000 00008", languages: "Hindi · English", experienceYears: 4 },
    { name: "Manoj", vehicleNumber: "DL 01 MC 6103", badge: "Courier-016", phone: "+91 00000 00015", languages: "Hindi · English", experienceYears: 5 },
    { name: "Ritu", vehicleNumber: "DL 01 MC 6104", badge: "Courier-021", phone: "+91 00000 00016", languages: "Hindi · English · Punjabi", experienceYears: 4 },
    { name: "Yusuf", vehicleNumber: "DL 01 MC 6105", badge: "Courier-025", phone: "+91 00000 00017", languages: "Hindi · Urdu · English", experienceYears: 6 },
    { name: "Neha", vehicleNumber: "DL 01 MC 6106", badge: "Courier-029", phone: "+91 00000 00018", languages: "Hindi · English", experienceYears: 3 },
  ],
};

function unitClassFromCallSign(callSign: string): UnitClass {
  const normalized = callSign.toUpperCase();
  if (normalized.includes("COURIER")) return "MED_COURIER";
  if (normalized.includes("BLS")) return "BLS_AMB";
  return "ALS_AMB";
}

export function driverProfileForUnit(unit: UnitIdentity): DriverProfile {
  const unitClass = unit.unitClass ?? unitClassFromCallSign(unit.callSign);
  const unitNumber = Number(unit.callSign.match(/(\d+)$/)?.[1]);
  const index = Number.isFinite(unitNumber) && unitNumber > 0
    ? (unitNumber - 1) % profiles[unitClass].length
    : Math.max(0, (unit.id ?? 1) - 1) % profiles[unitClass].length;
  const profile = profiles[unitClass][index];
  return {
    ...profile,
    unitType: unitClass === "ALS_AMB" ? "ALS" : unitClass === "BLS_AMB" ? "BLS" : "Courier",
  };
}
