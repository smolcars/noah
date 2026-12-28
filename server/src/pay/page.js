// The request is after the link's #, which browsers never send. Keep it that way: no requests from this page.
(function () {
  const $ = (id) => document.getElementById(id);

  function row(label, value) {
    const button = document.createElement("button");
    const name = document.createElement("span");
    const action = document.createElement("span");
    button.className = "row";
    button.type = "button";
    name.textContent = label;
    action.textContent = "Copy";
    action.setAttribute("aria-live", "polite");
    button.append(name, action);
    button.addEventListener("click", async () => {
      try {
        await navigator.clipboard.writeText(value);
        action.textContent = "Copied";
        setTimeout(() => (action.textContent = "Copy"), 2000);
      } catch {
        prompt(label, value);
      }
    });
    $("rows").append(button);
  }

  function draw(text) {
    const code = qrcode(0, "L");
    code.addData(text);
    code.make();
    const canvas = $("qr");
    const count = code.getModuleCount();
    const scale = Math.ceil(900 / count);
    canvas.width = canvas.height = count * scale;
    const context = canvas.getContext("2d");
    context.fillStyle = "#0a0a0a";
    for (let y = 0; y < count; y++) {
      for (let x = 0; x < count; x++) if (code.isDark(y, x)) context.fillRect(x * scale, y * scale, scale, scale);
    }
  }

  function show() {
    const hash = location.hash.slice(1);
    const paid = hash.startsWith("paid:");
    const uri = paid ? hash.slice(5) : hash;
    // Only a bitcoin: link ever becomes a button's target. # and ; would end the Android link's own part.
    const match = /^bitcoin:(?!.*[#;])([a-z0-9]*)\?([\x21-\x7e]*)$/i.exec(uri);
    $("rows").replaceChildren();
    $("request").hidden = !match || paid;
    $("get").hidden = paid;
    $("invalid").hidden = !!match;
    if (!match) return;

    const fields = new URLSearchParams(match[2]);
    const amount = fields.get("amount");
    const sats = /^\d+(\.\d{1,8})?$/.test(amount || "") ? Math.round(Number(amount) * 1e8) : 0;
    const label = fields.get("label") || "";
    // Anyone can write a link, so show a name only when it's an address you can check.
    const address = /^[a-z0-9._+-]{1,64}@[a-z0-9.-]{1,190}$/i.test(label) ? label : "";
    $("kind").textContent = paid ? "Marked as paid" : "Payment request";
    $("amount").textContent = sats ? "₿ " + sats.toLocaleString("en-US") : "Any amount";
    $("name").textContent = address;
    $("name").hidden = !address;
    if (paid) return;

    draw(uri);
    $("wallet").href = uri;
    $("noah").href = /android/i.test(navigator.userAgent)
      // Noah's payment sheet, or its Play Store page without Noah.
      ? "intent:" + uri.slice(8) + "#Intent;scheme=bitcoin;package=" + document.body.dataset.package + ";end"
      : "noahwallet:" + uri;
    if (address && !sats) row("Lightning address", address);
    if (fields.get("lightning")) row("Lightning invoice", fields.get("lightning"));
    if (fields.get("ark")) row("Ark address", fields.get("ark"));
    if (match[1]) row("Bitcoin address", match[1]);
    row("Full payment request", uri);
  }

  addEventListener("hashchange", show);
  show();
})();
