// Set once a blocked save has been reported, so the warning shows only once.
let storageWarned = false;

// Reads a saved setting, or the fallback when nothing is saved or the browser blocks storage.
export function stored(key, fallback) {
  try {
    const v = localStorage.getItem(key);
    return v === null ? fallback : v;
  } catch (ex) {
    return fallback;
  }
}

// Saves a setting; when the browser blocks storage the choice lasts only until the page reloads.
export function store(key, value) {
  try {
    localStorage.setItem(key, value);
  } catch (ex) {
    if (!storageWarned) console.warn("This browser blocks saved settings, so choices last until the page reloads.", ex);
    storageWarned = true;
  }
}
