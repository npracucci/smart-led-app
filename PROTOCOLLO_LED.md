# Protocollo Bluetooth (BLE) — Controller LED `ISP-` / `IDL-` / `ULK-`

Documentazione tecnica ricostruita dall'analisi dei pacchetti dell'app originale e dalle prove sul campo condotte su strisce LED iDeal LED / ideal LED+.

---

## 1. Servizio e Caratteristiche GATT

- **Prefissi nome dispositivo:** `ISP-`, `IDL-`, `ULK-`
- **Servizio principale:** `0xFFF0`
- **Caratteristiche:**
  - **Comandi cifrati (`TX`):** `d44bc439-abfd-45a2-b575-925416129600` (`…9600`) — pacchetti da **16 byte** cifrati con AES-128-ECB.
  - **Risposte / Notifiche (`RX`):** `d44bc439-abfd-45a2-b575-925416129601` (`…9601`) — pacchetti da 16 byte cifrati AES-128-ECB. Il primo byte del testo in chiaro (`d[0]`) indica la lunghezza della stringa ASCII di risposta (`d[1 .. 1+d[0]]`).
  - **Flusso dati in chiaro (`BULK`):** `d44bc439-abfd-45a2-b575-92541612960a` (`…960a`) — invio multi-frame **non cifrato** usato per palette colori e disegni/scene.
  - **Stream ritmo cifrato (`MIC / AUDIO`):** `d44bc439-abfd-45a2-b575-92541612960b` (`…960b`) — rilevata nei log del 14/12/2026 (`TR2309R012-01`), riceve pacchetti da **16 byte cifrati AES-128-ECB** ogni ~120 ms durante la modalità microfono del telefono (es. `02 00 01 ...` nel silenzio iniziale; significato completo dei byte da verificare con audio attivo).
- **Servizio OTA:** `0xAE00` — **mai toccato** dall'app.

> **Nota MTU / Dimensione frame su `…960a`:**
> - Se il collegamento BLE accetta Write Long / MTU ampio, i frame arrivano fino a **98 byte** (colori) o **100 byte** (14 tratti × 7 byte + 2 byte header per `DOOT`).
> - Se il dispositivo o browser rifiuta frame lunghi, si esegue fallback automatico a **20 byte** (18 byte di dati colore o 2 tratti da 7 byte per `DOOT`).

---

## 2. Cifratura AES-128-ECB

Tutti i pacchetti su `…9600` e le notifiche su `…9601` sono blocchi singoli da **16 byte** cifrati con **AES-128 in modalità ECB**:

```text
Chiave fissa (16 byte):
34 52 2A 5B 7A 6E 49 2C 08 09 0A 9D 8D 2A 23 F8
```

### Formato generico pacchetto in chiaro (16 byte)
```text
[len] [nome comando ASCII...] [argomenti...] [0x00 padding fino a 16 byte]
```
- `len`: solitamente `nome.length + args.length` (eccezioni documentate sotto, es. `DSTOP` usa `len = 5` anche con 1 argomento, `DOOT` usa `len = 4`).
- Vettori di verifica noti (da cattura reale):
  - `DOOD` LED `0`, modo `2`, velocità `100`, bianco `[255,255,255]`, luce `50%` → cifrato inizia con `BC 2A 8B`
  - `DEN 00` → cifrato inizia con `CB E9 30`

---

## 2bis. Avvio connessione dell'app originale (dai log btsnoop del 13/12/2026)

Dopo la connessione l'app del produttore fa uno scambio su un'altra caratteristica (handle `0x82`/`0x84`, pacchetti da 17 e 5 byte, tra cui la stringa ASCII `pass`), poi manda su `…9600`:

| Comando | Esempio in chiaro | Risposta |
| --- | --- | --- |
| `TIME` | `15 "TIME" 07 13 …` (data e ora) | — |
| `VE` | `03 "VE" 00` e `03 "VE" 01` | `V023.09.12.1` e `V122.12.02.1` (versioni firmware) |
| `CT` | `0E "CT" 01 01 00 00 00CA 00CA …` | `CONNECTOK` |

- In `CT` il valore `00CA` (= 202) è il numero di LED. L'app lo manda una seconda volta con il primo argomento a `00`.
- La nostra app non manda `TIME`, `VE` né `CT` e funziona lo stesso: non sono necessari.

> **Risposte:** dopo i `d[0]` caratteri validi il blocco contiene spesso resti di risposte precedenti (es. `DOODOK` seguito da `SPLACPO`). Va letto solo il numero di caratteri indicato in `d[0]`.

---

## 3. Comandi su Caratteristica `…9600` (Cifrati)

### 3.1 Accensione e Spegnimento (`TURN`)
| Byte | Valore | Significato |
| --- | --- | --- |
| `0` | `5` | Lunghezza |
| `1..4` | `"TURN"` | Comando |
| `5` | `0` o `1` | `0` = spegni, `1` = accendi |

### 3.2 Tinta Unita e Stili (`SGLS`)
| Byte | Valore | Significato |
| --- | --- | --- |
| `0` | `15` | Lunghezza |
| `1..4` | `"SGLS"` | Comando |
| `5` | `0..9` | Stile (`0` = tinta unita, `1..9` = stili 2–10) |
| `6` | `0` o `1` | Direzione (`0` = normale, `1` = inversa) |
| `7` | `100` | Costante |
| `8` | `0..100` | Velocità |
| `9..11` | `R1, G1, B1` | Colore 1 scalato per `pct / 100` (`Math.floor(v * pct / 100)`) |
| `12..14` | `R2, G2, B2` | Colore 2 scalato per `pct / 100` |
| `15` | `5..100` | Luminosità `pct` |

- **Uso nell'app originale:** nei log compare quasi solo lo stile `0`. La modalità fotocamera dell'app originale **non** colora i LED uno per uno: manda `SGLS` stile `0` con `Colore 1 = Colore 2`, un colore per tutta la striscia, circa 8,5 volte al secondo (mediana 118 ms tra un comando e l'altro), e aspetta ogni volta `SGLSOK`, che arriva in circa 25 ms.
- **Stili `1..9`:** sono effetti del controller, ma i loro nomi nell'app originale non sono verificati. Nell'app si chiamano provvisoriamente "Stile 2…10".

### 3.3 Effetti Controller + Palette (`MULT`)
1. Invio comando `MULT` cifrato su `…9600`:
   ```text
   [10] "MULT" [eff] [dir] [100] [speed] [num_colori] [pct]
   ```
   - `eff`: `1, 2, 3, 4, 5, 6, 7, 8, 9, 0` (corrispondenti ai 10 effetti dell'app).
   - `num_colori`: tipicamente `7` (palette standard: rosso, arancio, giallo, verde, blu, viola, bianco).
   - Attesa ACK `MULTOK` su `…9601`.
2. Invio dati colori in chiaro su `…960a` (chunk da `96` byte o fallback `18` byte):
   ```text
   [part.length + 1] [frame_index] [R0, G0, B0, R1, G1, B1, ...]
   ```
   - Ogni canale RGB è scalato per `pct / 100`.
   - Il controller risponde `MULTREOK` dopo ogni chunk intermedio e `MULTCPOK` alla chiusura.

### 3.4 Modalità Disegno Singolo LED (`DEN`, `DOOD`, `DSTOP`)
- **Entra in modalità disegno (`DEN`):**
  ```text
  [4] "DEN" [0x00]
  ```
  *(Nota: spegne/prepara la striscia per ricevere i singoli `DOOD`.)*

- **Colora singolo LED (`DOOD`, `type = 1`) o riempi tutta la striscia (`type = 0`):**
  ```text
  [13] "DOOD" [type] [pos_hi] [pos_lo] [mode] [speed] [R] [G] [B] [light] [0] [0]
  ```
  - `type = 1`: `pos` è l'indice del LED (`0..N-1`).
  - `type = 0`: `pos` è il numero totale di LED (`N`) da riempire.
  - `mode`: `2` = fisso, `0` = lampeggio, `1` = lampeggio con sfumatura. Verificato salvando tre disegni nell'app originale: identici tranne questo byte. Altri valori (`3, 4, 5`) non verificati.
  - `speed`: `1..100` (`100` se fisso).
  - `R, G, B`: colore già scalato per `light / 100`.
  - `light`: `1..100`.
  - ACK: `DOODOK`.

- **Esci da modalità disegno (`DSTOP`):**
  ```text
  [5] "DSTOP" [keep]
  ```
  - `keep = 1`: salva il disegno sul controller.
  - `keep = 0`: annulla/scarta.

### 3.5 Modalità Ritmo / Microfono Controller (`MIC`, `RSTOPR`) — dai log btsnoop del 14/12/2026
- **Avvia microfono integrato sul controller (`MIC`):**
  ```text
  [6] "MIC" [on] [sens] [style]
  ```
  - Osservati in cattura reale: `06 "MIC" 01 64 00` e 5 s dopo `06 "MIC" 01 64 01`.
  - `on`: `1` = attivo (dedotto).
  - `sens`: `0x64` (`100`, verosimilmente sensibilità `1..100`).
  - `style`: indice effetto microfono interno (`0, 1, ...`; numero massimo di stili e eventuale ACK su `…9601` da verificare sul campo).

- **Ferma modalità ritmo (`RSTOPR`):**
  ```text
  [6] "RSTOPR"
  ```
  - Osservato prima dell'avvio della modalità microfono (`06 52 53 54 4F 50 52`).

---

## 4. Invio Fotogrammi in Blocco (`DOOT` + `DOOTCP` + `DTARTCY`)

Permette di aggiornare l'intera striscia molto più velocemente rispetto a `N` comandi `DOOD`, usando Run-Length Encoding (tratti consecutivi di LED uguali).

### 4.1 Codifica a tratti (7 byte per tratto)
Ogni tratto consecutivo di LED con stesso colore scalato e stesso modo occupa **7 byte**:
```text
[count_hi] [count_lo] [R] [G] [B] [mode] [speed]
```
- `count`: numero di LED consecutivi (`1..65535`).
- `R, G, B`: già moltiplicati per `bri / 100`.
- `mode`: `2` fisso, `0` lampeggio, `1` lampeggio con sfumatura (`2` se spento).
- `speed`: `100` se `mode === 2`, altrimenti `60`.

### 4.2 Sequenza di invio fotogramma
1. **Apertura su `…9600`:**
   ```text
   [4] "DOOT" [num_frames & 0xFF]
   ```
   Attesa ACK `DOOTOK`.
2. **Invio chunk su `…960a` (in chiaro):**
   - Ogni frame contiene al massimo `14` tratti (98 byte + 2 header = 100 byte) oppure `2` tratti in modalità ridotta (14 byte + 2 header = 16 byte).
   ```text
   [data_len + 1] [frame_idx & 0xFF] [tratti...]
   ```
   - In modalità affidabile si attende `DOOTREOK` (o `ERROR`) per ogni chunk; in modalità veloce si inviano i chunk senza attendere ogni `DOOTREOK`.
3. **Chiusura su `…9600`:**
   ```text
   [6] "DOOTCP"
   ```
   Attesa ACK `DOOTCPOK`.
4. **Visualizzazione su `…9600` (`DTARTCY`):**
   ```text
   [8] "DTARTCY" [cy]
   ```
   - `cy = 1` mostra il fotogramma appena caricato (le coreografie live usano sempre `1`).
   - **Non verificato** se il controller risponde a `DTARTCY`: nei log dell'app originale non c'è nessuna risposta. L'app aspetta fino a 400 ms una risposta `DTART…`/`ERROR`; dopo 3 invii senza risposta si limita a una pausa fissa di ~80 ms prima del fotogramma successivo.

---

## 5. Cicli di Scene Salvati sul Controller (`SPLAY` + `SPLACP` + `STARTCY`)

Permette al controller di riprodurre autonomamente una sequenza ciclica di scene anche ad app chiusa.

### 5.1 Sequenza di caricamento
1. **Inizializzazione su `…9600`:**
   ```text
   [7] "SPLAY" [num_scene] [num_pacchetti_totali]
   ```
   Attesa ACK `SPLAYOK`. Limite di pacchetti totali `<= 255`: **dedotto** dal numero di pacchetto da 1 byte, non provato. Non è provato neanche il numero massimo di scene.
2. **Pacchetti scena in chiaro su `…960a`:**
   - **Scene di tipo effetto (17 byte totali):**
     ```text
     [16] [pkt_idx] [scene_idx] [dur_hi] [dur_lo] [12 byte descrittore scena]
     ```
     *(Esempio catturato dall'app originale per gli effetti 7 e 8: `01 07 01 32 50 02 df 00 00 ff ff ff` e `01 08 01 32 50 02 ee 00 00 ff ff ff`.)*

     Il **primo byte** del descrittore è il **tipo di scena**. Prove con la "Prova 5" (resto del descrittore `07 01 32 50 02 df 00 00 ff ff ff`):

     | Tipo | Cosa si vede | Stato |
     | --- | --- | --- |
     | `00` | sfumatura fissa dal rosso al bianco dal primo all'ultimo LED (i byte successivi forse letti come colori) | osservato |
     | `01` | effetto del controller; il **secondo byte** è il numero dell'effetto, come in `MULT` (provati `01`, `02`, `07`, `08`; `02` = LED che diventano rossi in sequenza) | verificato |
     | `02` | accesi fissi solo i primi e gli ultimi LED | significato sconosciuto |
     | `03` | niente | non valido? |
     | `04` | disegno contenuto nella scena (vedi sotto) | verificato |

     Non è chiaro il significato degli altri byte (`01 32 50 02 df/ee …`). I colori degli effetti sembrano venire dall'ultimo `MULT`.
   - **Scene di tipo disegno (`0x04`, usate per coreografie salvate):**
     Ogni scena viene suddivisa in pacchetti da massimo **13 tratti** (da 7 byte ciascuno):
     ```text
     [5 + b.length] [pkt_idx & 0xFF] [scene_idx] [dur_hi] [dur_lo] [0x04] [tratti da 7 byte...]
     ```
     - `dur`: durata della scena in **secondi interi** (2 byte big-endian). Verificato: `10` = 10 s, `1` = 1 s, e con `0` la scena dura comunque circa 1 s. Mandare la durata in decimi, centesimi o millesimi non accelera niente, quindi le animazioni salvate avanzano a scatti di almeno 1 s.
     - `pkt_idx` è progressivo su tutto il ciclo, non riparte a ogni scena. Una scena lunga occupa più pacchetti con lo stesso `scene_idx`. Esempio dall'app originale: 4 scene in 17 pacchetti, `SPLAY 04 11`.
     - Dimensione: l'app originale non supera i 97 byte (13 tratti), ma il controller ha accettato anche pacchetti da 132 byte (18 tratti) in un'unica scrittura.
     - Verificato sulla striscia: il ciclo continua a girare anche ad app chiusa.
   - Attesa ACK `SPLAREOK` (o `ERROR`) dopo ogni pacchetto.
3. **Chiusura su `…9600`:**
   ```text
   [6] "SPLACP"
   ```
   Attesa ACK `SPLACPOK`.
4. **Avvio ciclo su `…9600`:**
   ```text
   [8] "STARTCY" [0x01]
   ```

---

## 6. Note e Limiti Osservati
- **Velocità streaming live (`DOOT`):** dipende dalla latenza BLE e dal numero di tratti RLE (animazioni molto frammentate su 200+ LED generano più tratti e più frame su `…960a`, riducendo gli FPS).
- **Modalità veloce:** saltare l'attesa di `DOOTREOK` tra i chunk aumenta gli FPS ma, in caso di perdita di un pacchetto, `DOOTCP` o il fotogramma può fallire e richiedere il reinvio completo del frame.
- **Spegnimenti improvvisi durante l'invio dal telefono:** con l'invio fotogramma per fotogramma (`DOOT…DTARTCY` di continuo) a volte **tutti** i LED si spengono insieme per un tempo variabile, anche senza errori di invio, e più spesso in modalità veloce. La causa non è ancora chiarita; l'ipotesi è un `DTARTCY` perso o arrivato troppo presto.
- **Fermare un ciclo salvato:** non verificato. Si presume che un altro comando (`SGLS`, `MULT`, `DOOT`, `TURN`) lo interrompa.
- **Catturare i log Bluetooth (Android, btsnoop):** il file esportato finisce di solito 30-40 minuti prima del momento dell'esportazione, quindi le ultime azioni mancano. Conviene spegnere e riaccendere il Bluetooth del telefono, aspettare qualche minuto e poi esportare; prima di analizzarlo, controllare l'ora dell'ultimo pacchetto. Gli orari nel file sono in UTC.
- **Keep-awake:** durante lo streaming live o la mappatura con fotocamera è necessario `navigator.wakeLock.request('screen')` perché la sospensione dello schermo interrompe il loop JS / Web Bluetooth.
