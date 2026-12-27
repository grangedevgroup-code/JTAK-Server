"use strict";
// Sends this device's position to the server as a locate marker.
(function () {
  const status = document.getElementById("status");
  const button = document.getElementById("send");
  function say(text) {
    status.textContent = text;
  }
  button.addEventListener("click", function () {
    if (!navigator.geolocation) {
      say("This browser cannot share its location.");
      return;
    }
    button.disabled = true;
    say("Finding your position...");
    navigator.geolocation.getCurrentPosition(
      async function (pos) {
        const p = new URLSearchParams({
          latitude: pos.coords.latitude.toFixed(7),
          longitude: pos.coords.longitude.toFixed(7),
          name: document.getElementById("name").value.trim(),
          remarks: document.getElementById("remarks").value.trim(),
        });
        try {
          const r = await fetch("/locate/api?" + p.toString(), { method: "POST", credentials: "same-origin" });
          if (r.status === 401) {
            say("Sign in to the dashboard first, then reload this page.");
          } else if (!r.ok) {
            say("The server refused the location: " + (await r.text()));
          } else {
            say("Sent. Accuracy about " + Math.round(pos.coords.accuracy) + " m.");
          }
        } catch (e) {
          say("Could not reach the server.");
        }
        button.disabled = false;
      },
      function (err) {
        say("Location not available: " + err.message);
        button.disabled = false;
      },
      { enableHighAccuracy: true, timeout: 20000 },
    );
  });
  // The page comes with the button off, because a tap before this point would do nothing.
  button.disabled = false;
})();
