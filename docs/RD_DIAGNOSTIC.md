# Diagnostic R&D : l'outil permanent de recherche de Pitwall

Branche `claude/diagnostic-rd` (base `claude/black-box`, PR #98). PR brouillon, jamais fusionnée.
Déclencheur : GT7 1.73 (10/12/2026), prise en charge de Fanatec ITM. Objectif plus large : un seul geste pour capturer
TOUT ce qui sert à comprendre GT7 et Pitwall, à chaque nouvelle version du jeu ou de l'application.

## 1. Utilisation (Fold)
Garage → carte **Diagnostic R&D** :
1. Version de GT7 (écran titre de la PS5 ; la PS5 ne la transmet pas), mode (contre-la-montre, course hors ligne,
   Sport A/B/C, salon, autre), note facultative.
2. **Démarrer le diagnostic** depuis un menu de GT7. Pitwall lance seul la **sonde des formats** (environ 5 min,
   télémétrie coupée), puis reprend la télémétrie. Rouler. Rien d'autre à lancer.
3. **Terminer et partager** : un seul `Pitwall_RD_<date>_<mode>_GT7-<version>.zip`, vérifié, feuille de partage Android.

Une capture interrompue (fermeture brutale, plantage) reste sur le téléphone : « Exporter la capture interrompue ».

### Sonde des formats automatique (décision de Jeremy, 14/12/2026)
- Au démarrage, la sonde part seule **seulement** si Pitwall a reçu un paquet dans les 3 dernières secondes et que ce
  paquet dit « voiture hors piste » (0x8E bit 0 à 0 : menus, chargement). Sinon, la raison est notée dans le ZIP
  (pas de télémétrie, voiture en piste, sonde déjà en cours) et la capture continue normalement.
- Liste essayée : A à Z et `~`, avec un témoin « A » intercalé toutes les quatre lettres (`TelemetryClient.AUTO_SCAN`,
  32 essais). Une lettre inconnue ne fait rien envoyer à la PS5 ; le témoin renvoie des paquets lisibles.
- Arrêt : dès qu'un paquet lisible reçu pendant la sonde dit « voiture en piste », la sonde s'arrête et la télémétrie
  normale reprend au plus 2 s après (moins d'une minute après l'entrée en piste, au pire six lettres sans témoin).
- Résultats : événements `SONDE` (synthèse + un par octet essayé : paquets, tailles, clés connues, flux précédent
  encore actif) dans `app/events.jsonl`, repris dans `formats/formats.json` → `sonde_des_formats`. Le README dit si la
  sonde manque et pourquoi. Le bouton manuel du Garage reste disponible ; une sonde manuelle pendant une capture est
  aussi rangée dans le ZIP.
- **HYPOTHÈSE à vérifier sur PS5** : GT7 envoie des paquets dans ses menus (sinon la sonde ne part jamais et le ZIP le dit).

## 2. Contenu du ZIP (format `gt7pitwall-rd` v1)
| Fichier | Contenu | Nature |
|---|---|---|
| `manifest.json` | taille + SHA-256 de chaque fichier, complétude (présent / absent + raison), nombre d'échantillons de la trace | — |
| `README.md` | résumé, complétude, données manquantes, inventaire | CALCUL |
| `context.json` | version de GT7 et mode déclarés, note, version et build de Pitwall, téléphone, réglages (liste blanche) | DECLARATION |
| `raw/telemetry.gt7trace` | **tous** les paquets déchiffrés, sans décimation, + heure de réception (GT7PWTR1, rejouable) | MESURE |
| `raw/unknown_encrypted.bin` + `.json` | datagrammes que Pitwall ne sait pas déchiffrer, tels que reçus (16 par taille, 256 au plus) ; l'index dit quelles clés connues (A, B, ~, C) déchiffrent leur en-tête | MESURE / CALCUL |
| `formats/formats.json` | tailles reçues, illisibles par taille, changements de taille, heartbeat demandé / format reçu / replis, `sonde_des_formats` (réponse de la PS5 à chaque octet de heartbeat) | MESURE |
| `decoded/telemetry_10hz.csv` | télémétrie décodée (outil de la boîte noire) | MESURE |
| `decoded/measured.json` | qualité du flux, positions (0x84), immobilisations, ravitaillements, tours, pneus par tour, coupures | MESURE |
| `decoded/field_census.json` | par taille : octets toujours nuls, part non nulle de chaque octet ; rapport conseillé ; voitures 0x124 ; 8e rapport (0x120) | MESURE |
| `probes/position.txt` | diagnostic position 0x84/0x86, rejoué depuis la trace | MESURE |
| `probes/gap_hunter.csv` | Gap Hunter (mots inconnus et incertains autour des changements de position et de tour), rejoué | MESURE |
| `app/events.jsonl` | connexion, formats, erreurs, anomalies, plantage (pile), batterie, mémoire, boîte noire | MESURE |
| `app/performance.json` | histogramme du temps de calcul du moteur par paquet, enregistrement (pertes, délais), batterie, mémoire | MESURE |
| `app/format_log.txt`, `app/connexion.txt` | journal des formats existant | MESURE |
| `sessions/NN_<id>/` | pour chaque session de course recouvrant la capture : `race.json`, `timeline`, `strategy.jsonl` (décisions, verdicts V515), `radio.jsonl` (Véga), `diagnostics.json`, `laps.csv` (pas de seconde copie de la trace) | mixte |

Absent par construction et dit comme tel : version de GT7 non saisie, son, vidéo, secteurs, pénalités.
Confidentialité : adresses IP et formes de secret masquées ; la vérification refuse un ZIP où il en reste.

## 3. Coût en course (conception et mesures PC)
- Fil de réception UDP : compteurs sous verrou + file bornée vers le fil d'écriture gzip (le même recorder que la
  boîte noire). Aucune écriture disque, aucun calcul d'analyse. Les échantillons chiffrés (au plus 256) et les
  événements partent sur un fil séparé à file bornée ; file pleine = perte **comptée**, jamais d'attente.
- Gap Hunter, diagnostic position, recensement des champs, CSV 10 Hz : calculés **au moment du ZIP**, hors course.
- Point d'observation passif `TelemetryClient.datagramTap` (null hors capture : aucun coût) : ni la négociation, ni
  le heartbeat, ni le décodage ne changent. Moteur stratégique et radio non modifiés.
- Mesure PC (test `receiveThreadCostStaysSmallForAnHourAt60Hz`) : 216 000 paquets (1 h à 60 Hz), coût moyen par
  paquet sous 50 µs exigés, 0 perte d'enregistrement. **Non mesuré sur le Fold** : `app/performance.json` le dira.
- Stockage : trace gzip estimée 20 à 40 Mo/h (ESTIMATION de la boîte noire, à mesurer) ; limites 1,5 Go et 12 h par
  capture, 5 captures gardées ; 3 ZIP au plus dans le dossier de partage.
- Batterie : relevé chaque minute pendant la capture (téléphone entier, pas le diagnostic seul).

## 4. Pitwall Lab
- `lab replay raw/telemetry.gt7trace` : rejoue la capture dans le moteur.
- `lab rd-compare <A> <B> [rapport.md]` : A et B = ZIP R&D ou `.gt7trace`. Tailles de chaque côté, tailles nouvelles,
  octets nuls d'un côté et non nuls de l'autre, répartition du rapport conseillé (en piste), voitures 0x124 nouvelles.
  Aucune signification attribuée ; une différence peut venir de la voiture, du circuit ou du mode.
- Référence mesurée (10/12) : deux traces 1.72 de la même voiture (F-type Gr.3, format C) → **0 octet apparu, 0
  disparu** ; seul le rapport conseillé varie (circuit différent). C'est le bruit de fond attendu.

## 5. GT7 1.73 : état de la recherche (10/12/2026)
| Point | Statut | Source |
|---|---|---|
| ITM : vitesse, régime, rapport (8e sur GT DD Extreme), carburant, ABS/TC, répartition du freinage, position, tour, chronos, delta, drapeaux jaune/bleu, écart devant **et derrière** | CONFIRMÉ (annonce) | note officielle 1.73 (page anglaise complète) |
| Sur PlayStation, le jeu pilote lui-même l'écran du volant (pas d'appli Fanatec) ; avant la 1.73 seul Project Motor Racing le faisait, avec des défauts sur le BME | CONFIRMÉ (communauté) | forum Fanatec |
| Les données ITM passent par USB HID vers la base (protocole Fanatec, identifiants de paramètres) | CONFIRMÉ sur PC (rétro-ingénierie) ; HYPOTHÈSE sur PS5 | FanaBridge |
| Aucun nouveau format UDP signalé (A 296, B 316, ~ 344, C 368) | CONFIRMÉ à ce jour, jour de sortie | gt7-datalogger, gt-telemetry, gt7-udp, gt7-telemetry-collector |
| Les données ITM ne sont PAS dans l'UDP | **HYPOTHÈSE, non fermée** : à vérifier par capture | — |
| 8 emplacements de rapports déjà présents (0x104–0x120) ; 0x120 toujours nul sur nos voitures à 6-7 rapports | MESURE 1.72 ; signification du 8e : HYPOTHÈSE | traces locales |
| Nouvelles voitures et Autumn Ring : identifiants absents de la base publique (gt7info, MIT-0) le 10/12 | CONFIRMÉ | gt7info |

## 6. Protocole PS5 + Fold (moins d'une heure, rien d'autre à installer)
Préalable : installer l'APK de test, GT7 en 1.73. Si tu as un volant Fanatec ITM, le noter dans la note.
Pour chaque essai : Garage → Diagnostic R&D → version `1.73` → mode → **Démarrer** → rouler → **Terminer et
partager** (Drive ou conversation Claude). Un ZIP par essai.

1. **Contre-la-montre, 3 tours** (même voiture et circuit qu'une trace 1.72 si possible : F-type Gr.3 ou 963 '24).
   Sert à : formats, octets apparus, rapport conseillé (comparaison à la 1.72).
2. **Nouvelles voitures** : contre-la-montre, chacune des 7 voitures 1 tour, dans l'ordre de la note officielle ;
   écrire l'ordre dans la note. Sert à : identifiants 0x124 (validés par l'ordre, pas supposés).
3. **Autumn Ring** : un tour sur chaque tracé, noter l'ordre. Sert à : signatures de circuit (forme de la trace).
4. **Course hors ligne**, 3 tours, avec au moins un dépassement et une voiture derrière. Sert à : 0x84 en course,
   écarts devant/derrière dans l'UDP (s'ils existaient, des octets « apparus » varieraient avec l'écart).
5. **Course Sport** (A, B ou C, une par ZIP) : idem en ligne, drapeaux bleus possibles.
6. Option volant ITM : un essai avec le volant branché, un sans, même voiture et circuit. Une différence dans l'UDP
   serait une découverte ; aucune différence renforce l'hypothèse USB.

Analyse (ici, sur PC) : `lab rd-compare` 1.72 ↔ 1.73 pour chaque essai, lecture de `raw/unknown_encrypted.json`
et de `formats/formats.json`. Rien n'est intégré au moteur sans preuve reproductible sur plusieurs captures.

## 7. Tests (PC/CI ; rien n'est validé sur PS5 ni sur le Fold)
- Sonde automatique : `TelemetryClientTest.autoScanStopsAsSoonAsTheCarIsOnTrack` (fausse PS5 : menus puis piste),
  `RdCaptureTest.formatScanResultsGoIntoTheZip`, `scanNotLaunchedSaysWhyInTheZip`,
  `autoScanKeepsEveryLetterAndAReadableWitnessAtLeastEverySixLetters`.
- `RdCaptureTest` (core, 6 d'origine) : ZIP complet et vérifié (tailles 368/400, échantillons, clés testées, recensement,
  sessions de course, masquage), ZIP falsifié refusé, fermeture brutale récupérée et exportable, capture vide
  qui dit ce qui manque, coût du fil de réception sur 1 h à 60 Hz, rétention et nettoyage des saisies.
- `RdCompareTest` (lab, 1) ; `RdShareTest` (app, Robolectric) : FileProvider `rd/exports/`, un seul ZIP relu et vérifié.
- Non-régression : suite core + lab. `BlackBoxTest.oneHourAtSixtyHertzIsPackedInStreaming` échoue par moments dans
  la suite complète de ce conteneur à 4 cœurs, **aussi sur la branche de base sans ces changements** (test de débit
  sensible à la charge) ; il passe seul (15/15).
