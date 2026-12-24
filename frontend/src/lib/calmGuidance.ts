export interface CalmGuidance {
  reassurance: string;
  preparation: string;
}

const guidanceBands: CalmGuidance[][] = [
  [
    {
      reassurance: "{driver} is on the way. Take a steady breath and stay with the patient.",
      preparation: "Keep your phone handy and the entrance easy to find.",
    },
    {
      reassurance: "Help is on the way with {driver}. You do not need to manage everything at once.",
      preparation: "If practical, ask someone nearby to meet the ambulance.",
    },
  ],
  [
    {
      reassurance: "Help is about 3 minutes away. {driver} is getting closer.",
      preparation: "Unlock the main door or gate and clear space for the stretcher.",
    },
    {
      reassurance: "The ambulance is nearly there — about 3 minutes out.",
      preparation: "Keep the route to the entrance clear if you can.",
    },
  ],
  [
    {
      reassurance: "Almost there — about 2 minutes out. {driver} is on the way.",
      preparation: "Turn on entry lights or have someone wave near the road.",
    },
    {
      reassurance: "The ambulance should be nearby in about 1–2 minutes.",
      preparation: "Keep your phone close and the entrance clear.",
    },
  ],
  [
    {
      reassurance: "The ambulance is arriving nearby. {driver} is close.",
      preparation: "Keep ID and any current medicine list ready if easy to grab.",
    },
    {
      reassurance: "Help is here or just around the corner.",
      preparation: "Look toward the entrance and guide the crew in when they arrive.",
    },
  ],
];

export function calmGuidanceForEta(
  remainingMins: number | null,
  driverName: string,
  rotationIndex = 0,
): CalmGuidance {
  const band = remainingMins === null || remainingMins > 4
    ? 0
    : remainingMins > 2
      ? 1
      : remainingMins >= 1
        ? 2
        : 3;
  const messages = guidanceBands[band];
  const selected = messages[Math.abs(rotationIndex) % messages.length];
  return {
    reassurance: selected.reassurance.replaceAll("{driver}", driverName),
    preparation: selected.preparation,
  };
}
