# Striscia LED

Telecomando via Bluetooth per le strisce LED smart con controller **ISP** (dispositivi che si annunciano come `ISP-…`, `IDL-…` o `ULK-…`). È una web app installabile (PWA): si apre dal browser, si aggiunge alla schermata Home e funziona anche offline.

**Indirizzo:** https://npracucci.github.io/smart-led-app/

Tutto sta in un solo `index.html`, senza dipendenze né passaggi di build.

## Browser supportati

L'app usa il **Web Bluetooth**, che non tutti i browser hanno.

| Browser | Funziona? |
| --- | --- |
| Chrome per Android | Sì (consigliato, anche per installarla) |
| Chrome o Edge su Windows, macOS, Linux, ChromeOS | Sì |
| Safari, Chrome o qualsiasi browser su iPhone e iPad | No (iOS non ha il Web Bluetooth) |
| Firefox | No |

Serve anche un indirizzo **https** (o `localhost`): da un file aperto in locale (`file://`) il Bluetooth e l'installazione non funzionano.

La scheda Mappa usa la fotocamera posteriore; se il browser la blocca si può ricavare la mappa da un video.

## Installazione sul telefono

1. Apri https://npracucci.github.io/smart-led-app/ in Chrome per Android.
2. Vai nella scheda **Altro** e tocca **Installa l'app**, oppure dal menu ⋮ scegli **Installa app** / **Aggiungi a schermata Home**.
3. Al primo avvio tocca **Connetti** e scegli la striscia dall'elenco. Le volte successive basta **Riconnetti**.

### Portare la mappa da un altro indirizzo

Ogni indirizzo ha il suo spazio di salvataggio. Nella vecchia pagina vai in **Show › Mappa › Copia mappa**, poi nell'app nuova tocca **Importa mappa** e incolla.

## Le schede

### Colore
Tinta unita su tutta la striscia. Due colori a scelta (Colore 1 e Colore 2), luminosità, velocità e stile Normale o Inversa.

### Effetti
Dieci effetti animati gestiti dal controller, con luminosità, velocità e direzione. Usano i 7 colori dell'app: rosso, arancio, giallo, verde, blu, viola, bianco.

### Disegna
Colora i singoli LED con pennello e gomma, poi scegli come si comportano (Fisso, Respiro, Lampeggio). Ci sono **Riempi tutto**, **Cancella**, **Salva disegno** e **Annulla disegno**.

### Show
- **Coreografie**: animazioni calcolate dal telefono e inviate alla striscia, in movimento (Sfumatura, Arcobaleno, Dal centro, Spirale, Onde, Radar, Pioggia di luci…) o fisse, con colori A e B, angolo, bande e velocità. Si possono inviare con conferme o in modalità veloce. Se c'è una mappa, seguono la forma reale della striscia.
- **Mappa**: ricostruisce la posizione di ogni LED nello spazio. Con **Mappa dal vivo** la fotocamera guarda la striscia mentre i LED si accendono uno alla volta; in alternativa c'è **Fotocamera bloccata? Mappa da un video**. Dalla mappa si possono illuminare singoli LED, ricalcolare quelli stimati, copiarla e importarla.

### Altro
- Installazione dell'app.
- **Numero di LED** della striscia (predefinito 202) e **Disconnetti**.
- **Prove sul controller**: quattro prove sperimentali sul protocollo (immagine e DTARTCY, effetto con i colori A e B, tutta la striscia in un modo, partenze sfalsate).
- **Registro pacchetti**: tutti i pacchetti scambiati con il controller, con il tasto **Copia**.

## Come funziona

Il controller espone il servizio Bluetooth `0xFFF0`. I comandi viaggiano in pacchetti cifrati AES-128 (ECB); il protocollo è stato ricostruito osservando l'app originale. Impostazioni, disegni e mappa restano nel browser (`localStorage`), nulla viene inviato a server esterni.

## File

| File | A cosa serve |
| --- | --- |
| `index.html` | l'app intera (HTML, CSS e JavaScript) |
| `manifest.webmanifest` | nome, icone e modalità a schermo intero |
| `sw.js` | service worker: funziona offline e si aggiorna da sola |
| `icons/` | icone per la schermata Home |

## Pubblicazione su GitHub Pages

L'app è servita direttamente dal branch `main`, cartella `/ (root)` (Settings › Pages › Deploy from a branch).

**Per pubblicare un aggiornamento:**

1. Modifica i file e aumenta di uno il numero in `const CACHE = 'striscia-led-vN'` dentro `sw.js`. Così i telefoni scartano la copia vecchia salvata per l'uso offline.
2. Fai commit e push su `main`.
3. Dopo un minuto o due GitHub Pages pubblica la nuova versione. L'app installata si aggiorna alla successiva apertura con la rete attiva (a volte serve chiuderla e riaprirla una seconda volta).
