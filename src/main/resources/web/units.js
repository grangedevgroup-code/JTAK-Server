export const SECONDS_PER_DAY = 86400;

export const MS_PER_DAY = SECONDS_PER_DAY * 1000;

// Ports the server uses when the matching setting is empty.
export const DEFAULT_PORT = {
  federationV1: 9000,
  federationV2: 9001,
  federationToken: 9002,
  callRelay: 3478,
  voice: 64738,
  acmeChallenge: 80,
};

export const MAX_PORT = 65535;
