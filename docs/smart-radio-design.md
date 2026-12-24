# La Smart Radio — el diseño completo

**Fecha del diseño:** 14–15 de diciembre de 2026. **Actualizado:** 24–25 de diciembre de 2026 (las dos ramas de entrega).

Este documento es el registro completo del diseño de la Smart Radio de Stash: lo que el diseño original dijo, lo que las discusiones posteriores fijaron, y lo que las dos ramas implementan. La regla es «todo lo dicho, nada más»: cada peso, cada clave y cada regla citados aquí son exactamente los que el código lleva. Donde el código y este documento difirieran, el código manda y este documento se corrige.

Este documento viaja en ambas ramas de entrega: cada una implementa su mitad (la sección 14 o la 15) sobre la Smart Radio ya importada.

## 1. Qué es la Smart Radio

Una capa inteligente sobre las radios de Stash. Una radio sigue siendo lo que siempre fue: una cola de canciones que crece sola a partir de una semilla. La Smart Radio añade tres cosas:

- **Aprende** de cada gesto del oyente: lo que suena hasta el final, los saltos, las repeticiones, las vueltas atrás y los corazones.
- **Reordena el futuro** de la estación mientras suena, sin tocar nunca la canción que está sonando, la siguiente ya preparada, ni un «Reproducir a continuación» del oyente.
- **Explica** por qué está cada canción en la cola («Cerca de Slowdive, a la que vuelves siempre»), en una línea bajo su fila de «A continuación».

La capa vive detrás de una interfaz, `StashRadioIntelligenceEngine`, que es el único punto de contacto con el reproductor: el reproductor informa de lo que ve y pide candidatos; todo lo demás — la fila de sesión, los perfiles, las razones, el grupo de candidatos — queda dentro del motor. El contrato del reproductor, en un sitio: `stationStarted` cuando una estación abre (por ambas entradas), `stationEnded` cuando se acaba, `observed` para cada interacción que ve, `nextCandidates` en lugar del siguiente lote de la estación mientras haya sesión inteligente abierta, y `planQueue` tras cada cambio de canción con solo las canciones que puede mover.

Una sesión a la vez: una estación sustituye la cola; dos estaciones nunca coexisten. La sesión se escribe en el hilo principal (los ganchos del reproductor llegan allí); las escrituras de base de datos van por el hilo escritor de `RadioHistoryRepository`; el resumen global es la lectura cacheada de `RadioPreferenceAnalyzer`.

## 2. Los tres perfiles de aprendizaje

El diseño de su sección 2: tres perfiles que una estación puede consultar y alimentar.

- **GLOBAL** — el conocimiento general de Stash: lo que la app ya registra de por sí (el historial de escuchas, los saltos, los corazones de `tracks`), más las inferencias globales que las radios contribuyeron. Es el perfil del oyente entero.
- **SHARED** — lo que todas las radios que se suman tienen en común.
- **OWN** — el aprendizaje de esta radio en concreto (su sesión en vivo).

Los cinco interruptores son INDEPENDIENTES y combinables (`RadioProfilePolicy`): consultar el propio / el compartido / el global, contribuir al compartido / al global. Una radio puede consultar el global y el propio mientras contribuye al compartido; otra puede no contribuir a nada y aun así beber de lo que el usuario autorizó. **El aislamiento va de contribuir, nunca de leer**: una radio que no comparte nada puede seguir apoyándose en lo que le permitieron leer.

El modo (`RadioLearningMode`) es hoy un **resumen de compatibilidad** de la política fina: «off», «independent», «global». Las claves son las que la preferencia y las filas de sesión guardan, así que no se renombran jamás. Cada fila almacenada se lee verdadera: `RadioProfilePolicy.of(mode)` da la política que el modo significaba, y `parse` lee los cinco dígitos almacenados (propio, consulta-compartido, consulta-global, da-compartido, da-global).

En la combinación, cada perfil tiene su voz: el propio es la base, el compartido pesa 0.9 (`SHARED_WEIGHT`) y el global 1.0 (`GLOBAL_WEIGHT`), cada interruptor por su lado — la analítica combina los tres según la política de la estación y mezcla las inferencias globales que las radios contribuyeron en el perfil global que la propia historia deriva.

## 3. Las fuentes de aprendizaje

Solo integraciones que de verdad existen en la app — ninguna inventada —, cada una con sus **tres capacidades separadas** (la sección 3 del diseño): lo que puede enseñar (KNOWLEDGE), si ofrece candidatos para la cola (CANDIDATES) y si puede sonar ella misma (PLAYBACK). La disponibilidad de una fuente y sus capacidades nunca se mezclan: una fuente conectada con catálogo vacío es Conectada + Sin datos disponibles, no «apagada».

| Fuente | Enseña | Candidatos | Suena |
|---|---|---|---|
| Library (biblioteca local) | sí | sí | sí |
| Downloads (descargas) | sí | sí | sí |
| Liked songs (corazones) | sí | no | no |
| Listening history (historial) | sí | no | no |
| Spotify | sí | sí | no |
| YouTube Music | sí | sí | no |
| SoundCloud | sí | sí | sí |
| Last.fm | sí | sí | no |
| ListenBrainz | sí | no | no |

Las fuentes compatibles y autorizadas empiezan ENCENDIDAS, y cada una se apaga sola con su interruptor (`RadioSourceManager`). Los seis estados de la interfaz (Conectada, Desconectada, Sin permisos, Sin datos, Error de sincronización, No compatible) se calculan de las tablas propias de la app — los nueve recuentos que lee el perfil global — y nunca se confunden con las capacidades. La lista se guarda 30 segundos; un interruptor se escribe directo.

## 4. La estación: cómo abre y cómo crece

La estación abre exactamente donde su motor la abrió: la semilla primera, como esperan los caminos de arranque del reproductor y la vista previa de la hoja. El aprendizaje reordena el FUTURO, desde el primer llenado («grow») en adelante.

El grupo de candidatos (`RadioContinuationLoader`) guarda los lotes que el motor encontró hasta que la cola los quiere, para llenar hasta el tamaño del modo de un golpe y no lote a lote (el «la estación carga más cuando lo necesita» del diseño, sobre el paginado propio del motor — en una estación de YouTube Music, la siguiente página del token de continuación). Un lote vacío acaba la estación, una vez y para siempre; un motor que falla entrega lo que el grupo aún tenga y nunca revienta.

Las estaciones ILIMITADAS rellenan el futuro de vuelta a 50 canciones en cada llenado (`UNLIMITED_FILL_TARGET = 50`, el «rellenar antes de vaciarse» del diseño, aplicado desde el lado del motor).

## 5. La cola dinámica

La planificadora reordena el futuro propio de la estación — la región que la ventana (`QueueWindow`) delimita, caminándolo recto o barajado — y nunca toca la canción sonando, la siguiente preparada ni un «Reproducir a continuación»: el reproductor ya los excluye antes de llamar.

La preferencia por el orden del motor es pegajosa: un plan de puntuaciones iguales deja la cola exactamente como está, así que la cola nunca baila canción tras canción. La diversidad aguanta a un artista mientras su anterior elección siga al lado (`ARTIST_SPACING_PENALTY` 1.2 dentro de una ventana de 3), y una canción oída en cualquier cola en los últimos días suena un poco más fría (−0.8; el mismo conjunto sin repetición que las radios v2 usan).

## 6. Qué enseña cada gesto

Elegidos para que ningún salto aislado hunda a un artista («un aprendizaje que no sobre-reacciona a los saltos») y un corazón pese más que varias reproducciones («un corazón es una señal más fuerte que una escucha simple»). Un corazón en cualquier parte de la app llega al motor por el gancho en `LikeCoordinator`:

| Gesto | Artista | Canción |
|---|---|---|
| Escuchada entera | +1.0 | +0.5 |
| Salto temprano | −0.35 | −0.25 |
| Salto tarde (≥70% de la canción: «la terminó y siguió», no un veredicto) | −0.05 | −0.05 |
| Corazón | +3.0 | +2.0 |
| Corazón quitado (revierte lo enseñado, nunca por debajo de neutro) | −2.0 | −1.5 |
| Vuelta atrás | +0.5 | +0.5 |

Las repeticiones crecen: la n-ésima de la misma canción añade 0.6 + (n−1)×0.4, con tope 2.2. Dentro de la misma estación, un salto temprano a un artista lo enfría mucho más (−2.5 al artista, −2.0 a la canción). El orden propio del motor sigue contando al lado del perfil aprendido (peso 1.5): sus candidatos no son ruido que tirar. Todo se acota a [−10, +10] antes de ordenar, para que una señal ruidosa no sea dueña de la cola.

## 7. El reparto entre lo conocido y lo nuevo

Cinco niveles, 100/0, 75/25, 50/50, 25/75, 0/100 entre canciones que el oyente ya conoce y canciones por descubrir. La planificadora empuja la región futura hacia el nivel elegido (0.06 por canción fuera de objetivo) **sin filtrar jamás a un lado entero**. «Conocida» es un artista o canción que el perfil conoce: en el conjunto de artistas conocidos, en las canciones con corazón, o con puntuación de artista ≥ 0.35.

## 8. El tamaño de la cola

La estación abre con este número (o con tantos como el motor encontró) y rellena hasta él mientras suena: **50, 75, 100 o Ilimitado**. Ilimitado sigue creciendo mientras la cola se drena, exactamente como siempre hicieron las estaciones; cada llenado la devuelve a 50 canciones por delante.

## 9. La identidad musical

`RadioIdentityResolver`: identidad de grabación con **ISRC primero**, y clases de versión (remix, directo, remaster, acústico…) para que un original nunca se funda con su remix. La misma canción desde dos fuentes colapsa a una sola clave de cola. La dimensión álbum se suma a artista y canción en el perfil y en el recomendador; la alimentan los corazones, que conocen el álbum.

## 10. Recomendar más, recomendar menos y valorar la radio

- «Recomendar más»: el tirón del artista sube +1.5 y el de la canción +1.0.
- «Recomendar menos»: la canción se enfría claramente (−1.2) y su artista apenas (−0.5): una canción no es el artista.
- Con evidencia pobre sobre el porqué, el «menos» lleva una confianza conservadora (0.35 frente a 0.9): la deducción conservadora del diseño.
- Valorar una radio entera mueve un perfil como mucho 1.5: nunca un cambio radical.

Cada entrada de feedback guarda las claves de afinidad que movió, de modo que revertir revierte exactamente lo que se movió — y nada más.

## 11. Las razones

Por qué está cada canción, en una línea que la interfaz muestra bajo su fila («Cerca de Slowdive, a la que vuelves siempre»). Cinco clases: la semilla (`SEED`), un artista que el perfil dice que te gusta (`ARTIST_YOU_LIKE`), una canción que te gusta (`SONG_YOU_LIKE`), algo nuevo cerca de lo que te gusta (`NEW_NEAR_TASTE`), y la elección de la estación sin nada especial aprendido (`STATION_PICK`). Palabras planas, para que sobrevivan intactas al viaje de ida y vuelta a la base de datos: la forma almacenada es `tipo|detalle`, y `parse` lee exactamente eso.

## 12. La privacidad

El aprendizaje es propio del oyente y se puede borrar por alcances, todo contra las tablas PROPIAS de la Smart Radio (jamás el historial de escuchas, los corazones o las descargas):

- **Esta estación**: todas las sesiones que abrieron con esa etiqueta de semilla.
- **Compartido / Global**: lo que cada perfil aporta, con su registro original de eventos (reconstruible repitiéndolo).
- **Fuentes conectadas**: los interruptores de cada fuente.
- **Todo**: cada fila que la Smart Radio posee, en una transacción.

La pantalla de privacidad lee el registro de cambios, y una exportación JSON estructurada saca todo lo aprendido. Las filas detalladas de interacciones son caché: lo que se queda son los resúmenes (los perfiles construidos a partir de ellas) — la política de largo plazo del diseño.

## 13. Los ajustes

Ajustes > Reproducción, tres filas propias de la Smart Radio, todas tomadas como instantánea por la estación al arrancar (un cambio aplica a la siguiente estación, nunca a mitad de canción):

- **Modo de aprendizaje**: Apagado / Independiente / Global. Apagado es la radio exactamente como era: el orden del motor, sin reordenar. El modo global además invalida la caché del perfil global en cada corazón puesto o quitado, para que lo aprendido de una radio alimente enseguida a las demás.
- **Tamaño de la cola**: 50 / 75 / 100 / Ilimitado.
- **Mezcla de descubrimiento**: los cinco niveles de la sección 7.

Cada fila abre su hoja de elección con la explicación de cada opción bajo su nombre.

## 14. La rama híbrida: los tres motores y la capa inteligente

La rama `feat/smart-radio-hybrid` convierte el diseño en su forma híbrida: **los tres motores existentes producen candidatos y la Smart Radio es la capa inteligente que los aprende, puntúa, filtra, reordena y explica.**

Los tres motores que ya tenía Stash, elegibles en Ajustes como siempre:

- **Stash** (`RadioEngineId.STASH`) — la radio propia de Stash desde recomendaciones v2.
- **Stash Classic** (`CLASSIC`) — el generador v1, guardado tal como era.
- **YouTube Music** (`YOUTUBE_MUSIC`) — el algoritmo propio de YouTube Music (`/next` con un id de lista `RD…`).

`RadioHybridCandidates` es el grupo híbrido: en el primer llenado, la sesión pide a cada OTRO motor ligado su propia estación sobre la misma semilla (la semilla de una canción, la convención propia de la app — «un motor que solo conoce una semilla arranca de la primera»), guarda los lotes de cada uno en su propio cargador y toma en round-robin: los candidatos del motor elegido conservan su orden, los de los demás se suman detrás, y una canción que dos motores encontraron se pone en cola UNA VEZ (por la clave de canción de la app, `SongKey`, así la misma canción bajo dos nombres o dos ids sigue siendo una). El descarte dura toda la sesión: un llenado nunca vuelve a entregar una canción que uno anterior ya puso.

Las reglas que hereda de `RadioEngines`: una estación abre exactamente donde su motor elegido la abrió; un motor que no puede servir esta semilla — sin cuenta enlazada, una cookie que murió — se salta, nunca un fallo y nunca una estación vacía; y una compilación con un solo motor corre exactamente como la Smart Radio de un motor siempre corrió. Los demás motores se preguntan PEREZOSAMENTE, en el primer llenado: la estación abre al instante, y «cargar más cuando lo necesita» es el momento de preguntarles. El límite es 2 motores auxiliares por sesión y 4 pasadas de round-robin por toma.

## 15. La rama independiente: la cuarta radio

La rama `feat/smart-radio-independent` añade la CUARTA radio, `RadioEngineId.SMART` (clave «stash_smart», la que la preferencia guarda desde su primer día y por tanto jamás se renombra): una estación TOTALMENTE independiente que no le pregunta a ningún otro motor, ni a Last.fm ni a YouTube Music, por nada.

Sus candidatos salen solo de la biblioteca del oyente — las canciones ya descargadas en el teléfono — ordenadas por lo que escucha y corazona: la fila propia de la semilla abre la estación (el id real que la cola, los corazones y los scrobbles conocen), después los artistas más presentes de su biblioteca, cada artista con sus canciones las más sonadas primero y rotadas por sorteo, con el espacio entre artistas que la v2 enseñó, sin repetir ninguna canción, y pasando por encima del artista que ya no tiene nada. Sin búsquedas en red: `available()` es que la biblioteca tenga canciones, y con la biblioteca vacía la fila del selector se muestra listada pero no elegible, con la razón, como cualquier otro motor que aún no puede servir.

La cuarta radio aparece sola en el selector de Ajustes (el selector lista los motores que la compilación tiene): la fila «Smart Radio», con su descripción propia. Recibe la capa inteligente igual que las demás: con el aprendizaje encendido, la Smart Radio aprende de ella y reordena su futuro; apagado, es una radio biblioteca llana y buena por sí sola.

## 16. Lo que sostienen las pruebas

Comunes a ambas ramas (llegaron con la importación y sus tres commits):

- `PlayerRepositorySmartRadioTest` — los invariantes del reproductor: las tres representaciones de la cola, el crossfade, el prefetch, el aleatorio, «A continuación», la ventana.
- `StashRadioIntelligenceEngineTest` — el motor: la estación abre con la primera canción de su motor y el resto se reordena; una lección sube a su artista en el siguiente plan; un salto temprano enfría sin tocar a los iguales; el llenado toma del grupo; el modo limitado pide el relleno justo; aprendizaje apagado no abre sesión; cerrar la sesión la cierra.
- `RadioLearningManagerTest`, `RadioQueueManagerTest`, `RadioRecommendationEngineTest`, `RadioContinuationLoaderTest`, y `MigrationV84V85Test` para la base de datos.

La rama híbrida añade: `RadioHybridCandidatesTest` (el grupo: el orden y el descarte, un motor que no puede servir se salta, la pereza — solo se le pregunta al tomar —, y una canción nunca dos veces entre llenados) y las dos pruebas de cableado dentro de `StashRadioIntelligenceEngineTest` (el llenado mezclado, y el llenado intacto sin motores ligados).

La rama independiente añade: `SmartRadioStationEngineTest` (la semilla abre, un artista sin nada se pasa sin bloquear, ninguna canción dos veces por largas que crezca la estación, y una biblioteca vacía es «no disponible», nunca un fallo).

**Límite honesto de esta entrega**: nada de esto se ha compilado en local (este entorno no tiene SDK de Android ni Gradle). El veredicto es la CI del repositorio cuando corra sobre estas ramas.

## 17. Migración y compatibilidad

- **Base de datos v85**: las tablas `radio_sessions`, `radio_interactions`, `radio_queued_reasons` + `MIGRATION_84_85` + su test. El `85.json` exportado se generó del `84.json` del checkout más las tres entidades nuevas, de modo que los assets del test de migración lo llevan; KSP lo reexporta (las mismas tablas) en la siguiente compilación local.
- **Claves que jamás se renombran** (las que las preferencias y las filas guardan): los modos «off»/«independent»/«global»; los motores «stash»/«stash_classic»/«youtube_music» y la cuarta «stash_smart»; los tamaños «50»/«75»/«100»/«unlimited»; los niveles «known»/«mostly_known»/«balanced»/«mostly_discovery»/«discovery»; los cinco dígitos 1/0 de la política; las razones `tipo|detalle`.
- **Filas antiguas se leen verdaderas**: `RadioProfilePolicy.of(mode)` da la política que el modo significaba; un motor almacenado desconocido cae al predeterminado; una preferencia de tamaño o nivel ilegible cae a la suya.

## 18. Limitaciones conocidas

- No compilado en local (sin SDK de Android ni Gradle en este entorno); la CI es el veredicto.
- Los candidatos de YouTube Music piden una cuenta enlazada; una cookie que murió después de enlazar cae con la misma regla de reserva de `RadioEngines` (Stash primero, luego Classic).
- Los motores auxiliares del grupo híbrido se preguntan una vez por sesión; si ninguno puede servir, la sesión corre con los candidatos del motor elegido, tal como la rama de un motor.
- El `85.json` exportado fue generado a mano del checkout; KSP reexportará las mismas tablas en la siguiente compilación (mismo contenido, mismas tablas).

## 19. Registro de decisiones

- **14–15/12/2026** — el diseño: las estaciones que aprenden y la cola dinámica.
- **18/12/2026** — la importación verificada (`6aec99ad`, ZIP sha256 6fca0f34…): el paquete de inteligencia, las tablas v85, el reproductor que aprende y reordena, los ajustes; la retirada del flujo de importación en el mismo commit. Después, el mismo día: los tres perfiles se vuelven combinables (`ca883476`); la memoria persistente (compartida + global), el gestor de fuentes y las claves de identidad musical (`2c13dde`); los recuentos de estado y los borrados por alcance en el DAO, la analítica por política y el feedback con claves de afinidad (`b32e937`); el merge de upstream (`44eee5fe`).
- **24–25/12/2026** — la decisión de Josué en dos ramas: `feat/smart-radio-hybrid` lleva el grupo híbrido (los tres motores producen candidatos; la Smart Radio, la capa inteligente); `feat/smart-radio-independent` lleva la cuarta radio totalmente independiente. La entrega por PR queda CONGELADA hasta que Josué lo diga; mientras tanto, el estado se reporta por chat.
