# Catalogo MariaDB condiviso `sounds`

Il catalogo `sounds` vive sullo stesso server MariaDB dei cataloghi dei bot. Contiene suoni, soundboard, tag, ascolti, voti e commenti. I cataloghi dei bot conservano i greeting e le playlist. I file audio e le immagini continuano a usare i riferimenti già salvati.

1. Verificare che il catalogo sorgente abbia tutte le migrazioni dei suoni già applicate. Identificare i cataloghi da cui provengono i greeting. La procedura copia una sola sorgente autorevole, senza cambiare gli ID. Se più sorgenti hanno suoni diversi, serve una mappa degli ID prima di unirle.
2. Sospendere le scritture al catalogo durante la copia e il cambio del binario. Creare le tabelle da [001-schema.sql](001-schema.sql), derivato dal dump fornito. Lo schema richiede nomi di soundboard univoci per server. Verificare eventuali duplicati sorgente prima della copia.
3. Eseguire [002-copy-catalog.sql](002-copy-catalog.sql) con il **catalogo sorgente** selezionato come database iniziale nel client MariaDB. Il nuovo catalogo deve essere vuoto. La copia mantiene gli ID, i contatori e le relazioni e annulla la transazione se una scrittura fallisce.
4. Verificare i conteggi delle otto tabelle e i riferimenti ai file. Eseguire [003-greeting-reference.sql](003-greeting-reference.sql) con ciascun catalogo di bot che usa i greeting come database iniziale, dopo avere verificato che i relativi `sound_id` corrispondano ai suoni in `sounds`. La tabella rimane nel catalogo del bot.
5. Avviare i binari aggiornati con accesso a `sounds` e al rispettivo catalogo privato. Verificare dal bot principale e da BeeBot Music la lettura dello stesso suono e il salvataggio di greeting distinti. Verificare inoltre una scrittura sul catalogo e la relativa lettura via API.

La copia lascia intatte le tabelle sorgenti. Se si deve ripristinare il binario precedente dopo aver ripreso le scritture, riconciliare prima le modifiche successive alla copia.
