// Only short links fetch data. The fragment stays in the browser for both formats.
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
    let code = qrcode(0, "M");
    try {
      code.addData(text);
      code.make();
      $("logo").hidden = false;
    } catch {
      // Keep legacy requests that only fit at the lowest correction level scannable.
      code = qrcode(0, "L");
      code.addData(text);
      code.make();
      $("logo").hidden = true;
    }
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
    // Only a bitcoin: link ever becomes a button's target. # and ; would end the Android link's own part. Names are
    // plain, because wallets differ on decoding them.
    const link = /^bitcoin:(?!.*[#;])([a-z0-9]*)\?((?:[\w-]+=[\x21-\x25\x27-\x7e]*(?:&|$))+)$/i.exec(uri);
    const fields = new URLSearchParams(link ? link[2] : "");
    // Wallets read an unusual amount in different ways. Refuse the link instead of showing the wrong one.
    const amounts = [...fields].filter(([name]) => /^(req-)?amount$/i.test(name)).map(([, value]) => value);
    const sats = amounts.length && /^\d{1,8}(\.\d{1,8})?$/.test(amounts[0]) ? Math.round(Number(amounts[0]) * 1e8) : 0;
    const match = amounts.length === (sats ? 1 : 0) && sats <= 21e14 ? link : null;
    $("rows").replaceChildren();
    $("request").hidden = !match || paid;
    $("get").hidden = paid;
    $("invalid").hidden = !!match;
    if (!match) {
      $("kind").textContent = "Noah";
      $("amount").textContent = "Payment request";
      $("name").hidden = true;
      return;
    }

    const label = fields.get("label") || "";
    // Anyone can write a link, so show a name only when it's an address you can check.
    const address = /^[a-z0-9._+-]{1,64}@[a-z0-9.-]{1,190}$/i.test(label) ? label : "";
    $("kind").textContent = paid ? "Marked as paid" : "Payment request";
    $("amount").textContent = sats ? "₿ " + sats.toLocaleString("en-US") : "Any amount";
    $("name").textContent = address;
    $("name").hidden = !address;
    if (paid) return;

    $("noah").href = /android/i.test(navigator.userAgent)
      // Noah's payment sheet, or its Play Store page without Noah.
      ? "intent:" + uri.slice(8) + "#Intent;scheme=bitcoin;package=" + document.body.dataset.package + ";end"
      : "noahwallet:" + uri;
    showWallet(uri, match[1], fields);
  }

  function showWallet(uri, bitcoin, fields) {
    $("wallet").href = uri;
    $("wallet").hidden = false;
    $("rows").replaceChildren();
    if (fields.get("lightning")) row("Lightning invoice", fields.get("lightning"));
    if (fields.get("ark")) row("Ark address", fields.get("ark"));
    if (bitcoin) row("Bitcoin address", bitcoin);
    row("Full payment request", uri);
    // Some requests are too long for a QR code. Their buttons still work.
    try {
      draw(uri);
      $("code").hidden = false;
    } catch {
      $("code").hidden = true;
    }
  }

  function shortLink() {
    const path = /^\/pay\/([a-z0-9_-]+(?:\.[a-z0-9_-]+)*)(?:\/([1-9][0-9]{0,6}))?$/.exec(location.pathname);
    const prefix = { mainnet: "bc", signet: "tb", regtest: "bcrt" }[document.body.dataset.package.split(".").pop()];
    if (!path || Number(path[2]) > 1000000) return;

    const name = path[1];
    const address = name + "@" + document.body.dataset.domain;
    const base = "/pay/" + name;
    const boat = $("logo").src;
    $("logo").addEventListener("error", () => { $("logo").src = boat; }, { once: true });
    $("logo").src = base + "/avatar.png";
    // Only the on-chain destination varies on a fragment change. Keep the same invoice,
    // even when the address changes while the invoice is being generated.
    let fields;
    function render() {
      const bitcoin = location.hash.slice(1);
      const valid = !bitcoin || (bitcoin.startsWith(prefix + "1") && /^[a-z0-9]{14,90}$/.test(bitcoin));
      $("request").hidden = !valid;
      $("invalid").hidden = valid;
      if (!valid || fields === undefined) return;
      $("chain").hidden = !bitcoin;
      if (fields) {
        showWallet("bitcoin:" + bitcoin + "?" + fields, bitcoin, fields);
      } else {
        // With no invoice, offer the link's unverified address for manual checking only.
        $("rows").replaceChildren();
        if (bitcoin) row("Bitcoin address", bitcoin);
      }
    }
    addEventListener("hashchange", render);
    render();
    $("wallet").hidden = true;
    $("name").hidden = false;
    $("name").textContent = address;
    $("kind").textContent = "Payment request";

    function recipient(sats) {
      const url = location.origin + base + (sats ? "/" + sats : "");
      $("noah").href = /android/i.test(navigator.userAgent)
        ? "intent://" + location.host + new URL(url).pathname + "#Intent;scheme=" + location.protocol.slice(0, -1) + ";package=" + document.body.dataset.package + ";end"
        : "noahwallet:" + url;
      $("amount").textContent = sats ? "₿ " + sats.toLocaleString("en-US") : "Any amount";
    }

    async function generate(sats) {
      $("status").hidden = false;
      $("code").hidden = $("wallet").hidden = true;
      $("rows").replaceChildren();
      if (!Number.isInteger(sats) || sats < 1 || sats > 1000000) {
        $("status").textContent = "Enter 1 to 1,000,000 sats.";
        return;
      }
      recipient(sats);
      $("entry").hidden = true;
      $("status").textContent = "Preparing QR code…";
      try {
        const response = await fetch(base + "/invoice?amount=" + sats * 1000, { method: "POST", redirect: "error" });
        if (!response.ok) throw Error();
        const { pr, ark } = await response.json();
        if (!pr || !ark) throw Error();
        const amount = (sats / 1e8).toFixed(8).replace(/0+$/, "");
        fields = new URLSearchParams({ amount, lightning: pr, ark, label: address });
        render();
        $("status").hidden = true;
      } catch {
        fields = null;
        render();
        $("status").textContent = "Couldn’t prepare this payment. Reload the page to try again.";
      }
    }

    recipient(Number(path[2]));
    if (path[2]) {
      const ready = () => {
        if (document.visibilityState !== "visible" || $("request").hidden) return;
        removeEventListener("hashchange", ready);
        document.removeEventListener("visibilitychange", ready);
        generate(Number(path[2]));
      };
      addEventListener("hashchange", ready);
      document.addEventListener("visibilitychange", ready);
      ready();
    } else {
      $("entry").hidden = false;
      const entered = () => /^[0-9]+$/.test($("sats").value) ? Number($("sats").value) : 0;
      $("sats").oninput = () => {
        const sats = entered();
        const valid = sats >= 1 && sats <= 1000000;
        $("noah").hidden = !!$("sats").value && !valid;
        $("status").hidden = true;
        recipient(valid ? sats : 0);
      };
      $("generate").onclick = () => generate(entered());
    }
  }

  if (location.pathname === "/pay") {
    addEventListener("hashchange", show);
    show();
  } else {
    $("invalid").hidden = false;
    shortLink();
  }
})();
