# DBF Plus Android — DBFPlusUnicornio

Editor de tablas **DBF**, **SQLite** y cliente **MySQL/MariaDB** para Android,
escrito en Kotlin. Es una reimplementación libre inspirada en DBFPlus (Windows,
Delphi/VCL): no contiene código del ejecutable original, solo lee/escribe los
mismos formatos.

- **Nombre del APK:** `DBFPlusUnicornio.apk`
- **Autor:** UnicornioSoftware (USC)
- **Versión:** 1.0.5 (`versionCode 5`)
- **Motor:** DBF (dBASE III/IV, FoxPro, Visual FoxPro) · SQLite · MySQL/MariaDB
- **Plataforma:** Android 7.0+ (minSdk 24, targetSdk 36)

---

## 1. Presentación

La app arranca con un splash con un unicornio, el nombre de la app y la leyenda
**Desarrollado por UnicornioSoftware (USC)**. Dura menos de 2 segundos

- Imagen del unicornio: **Propiedad de Unicornui Software** (licencia MIT).
- Fondo, halo y estrellas son vectores propios, sin conexión.
- En Android 12+ el splash del sistema usa los mismos colores e imagen.

La interfaz tiene variantes para **horizontal**: la lista de recientes pasa a dos
columnas, la grilla gana altura, el alta de tablas pone nombre y tipo en una fila
y los diálogos ajustan su contenido para que los botones siempre queden a la
vista. Al girar se conservan la tabla abierta, la búsqueda, el filtro, el orden,
la posición y los cambios sin guardar.

---

## 2. Funciones con DBF

### Apertura y visualización
- Abrir un `.dbf` suelto o una **carpeta** (recomendado si la tabla usa memo).
- Grilla virtualizada con desplazamiento horizontal/vertical, columnas
  configurables y altura de fila ajustable; soporta tablas de **miles o cientos
  de miles de registros** sin cargar todo en memoria.
- Mostrar/ocultar columnas y ver el registro en vista de formulario.

### Búsqueda y filtrado
- **Buscar valor**: por campo, con opción de ignorar mayúsculas y búsqueda
  parcial.
- **Buscar palabra**: recorre todos los registros y muestra las coincidencias.
- **Filtro múltiple** por condiciones AND (campo, operador, valor).
- **Reemplazar en todos los registros**: busca y sustituye texto en un campo o
  en todos los campos de texto, con opciones de ignorar mayúsculas, palabra
  completa y "solo registros visibles (filtrados)". Cuenta los reemplazos
  realizados. *(Nuevo en 1.0.5.)*

### Edición de datos
- Editar un registro campo por campo con validación por tipo (numérico, fecha,
  lógico, etc.).
- Alta de registros, borrado lógico (marca `*`), recuperación y **deshacer la
  última edición** (pila de hasta 30 cambios). *(Deshacer es nuevo en 1.0.5.)*
- Botón **Deshacer cambios de este registro** dentro del editor.
- Copiar fila o valor de campo al portapapeles.
- Compactar (Pack) y vaciar (Zap).
- Imprimir o guardar como PDF con el servicio de impresión de Android.

### Estructura y metadatos
- Listar, añadir, renombrar, cambiar tipo/tamaño, copiar y eliminar campos.
- Información de tabla: tipo, codepage, cabecera, tamaño de registro, memo…
- Tipo de tabla: dBASE III/IV, FoxPro 2.x, Visual FoxPro.
- Memo `.dbt` (dBASE III/IV) y `.fpt` (FoxPro/VFP): lectura y escritura.

### Índices
- Índices **NDX**: crear, listar, reindexar y aplicar/quitar orden.

Tipos DBF soportados: `C N F D L M I B Y T @ +`.

### Importar
- **CSV** (detecta separador y títulos) con mapeo columna → campo.
- **XLSX** nativo (ZIP + XML) con mapeo columna → campo.

### Exportar
- CSV (`;` o `,`), **XLS (SpreadsheetML)**, HTML, XML, JSON, RTF, SQL y DBF.
- Todas las exportaciones de texto se escriben en **UTF-8** (el CSV con BOM para
  que Excel respete acentos y ñ).
- Guardar en el archivo original o **Guardar como**.

---

## 3. Funciones con SQLite

- Abrir `.db`, `.sqlite`, `.sqlite3` desde el selector o desde una carpeta.
- Listar tablas y vistas de la base.
- Ver hasta 2000 filas por tabla con búsqueda en todas las columnas de texto.
- Editar, insertar y borrar filas (usa `rowid`; las vistas y tablas
  `WITHOUT ROWID` se muestran en solo lectura).
- Consola SQL integrada (SELECT/PRAGMA muestran resultados; el resto ejecuta).
- Guardar los cambios en el archivo original o en una copia.
- Exportar la tabla actual a un **DBF** y abrirla con el editor DBF.
- Menú completo: navegación por registros, mostrar/ocultar columnas, altura de
  filas, añadir/renombrar/eliminar columnas, índices, `VACUUM`, `REINDEX` y
  contar registros.

**Limitaciones:** no abre bases cifradas (SQLCipher). Si la base usa WAL,
conviene abrir la carpeta para copiar también `-wal` y `-shm`.

---

## 4. Funciones con MySQL / MariaDB

- Conectar a un servidor MySQL/MariaDB de la red local (host, puerto, usuario,
  contraseña y base de datos).
- Listar las tablas de la base y abrirlas en una grilla **paginada/virtualizada**.
- **Muestra todos los registros** de la tabla (sin el límite anterior de 300;
  use paginación para tablas grandes).
- Conexión JDBC con `characterEncoding=UTF-8` y `characterSetResults=UTF-8`, de
  modo que acentos y ñ se conservan en la lectura.
- Exportar una tabla MySQL a **DBF** en varios formatos:
  - dBASE III Plus (`.dbt`)
  - dBASE IV (`.dbt`)
  - FoxPro 2.x (`.fpt`)
  - Visual FoxPro (`.fpt`)
- Exportación **por lotes (streaming)** para no cargar toda la tabla en memoria.
- **Exportar todas las tablas a un ZIP** que agrupa los `.dbf` (y sus memo).
- Opción **DBF con mapeo de columnas (ZIP)**: además de los `.dbf`, genera
  `<tabla>_map.txt` (UTF-8) con la correspondencia `original -> DBF`.
- Importar un volcado **SQL** (`.sql`): fija `SET NAMES utf8` al inicio y omite
  las sentencias que cambian el charset, para no romper los acentos.

---

## 5. Cómo trabaja con los archivos

1. El archivo elegido se copia a `files/tables/<timestamp>/` dentro de la app.
2. Se edita esa copia (más rápido y seguro).
3. "Guardar" escribe la copia de vuelta en el documento original elegido.
4. Si el `.dbf` usa memo, conviene abrir la **carpeta** para que también se
   copie el `.dbt`/`.fpt` hermano. En SQLite pasa lo mismo con `-wal`/`-shm`.

---

## 6. Codificación de caracteres

- Codepage DBF por defecto: **windows-1252** (0x03), coherente con xBase en
  español.
- Exportaciones de texto (CSV/JSON/SQL/HTML/XML): **UTF-8**.
- Importación CSV: lee en UTF-8 con detección de BOM y respaldo windows-1252.
- Importación SQL: fuerza `SET NAMES utf8` y descarta cambios de charset.
- MySQL: conexión y resultados en UTF-8.

---

## 7. Estructura del código

```
app/src/main/java/com/dbfplus/android/
├── dbf/
│   ├── DbfTable.kt     motor: cabecera, registros, pack, zap, estructura
│   ├── DbfField.kt     descriptor de campo y validación
│   ├── MemoStore.kt    memo .dbt y .fpt
│   ├── NdxIndex.kt     índices NDX
│   └── CodePages.kt    codepages (ANSI, DOS, etc.)
├── mysql/
│   ├── MySqlClient.kt        conexión JDBC y consultas
│   ├── MySqlDbfExporter.kt   exportación MySQL → DBF (4 formatos, ZIP, mapeo)
│   └── SqlDumpImporter.kt    importación de volcados .sql
├── io/
│   ├── Exporters.kt    exportación CSV/XLS/HTML/XML/JSON/RTF/SQL/DBF
│   ├── CsvReader.kt    lector CSV (comillas, saltos de línea)
│   ├── XlsxReader.kt   lector XLSX nativo (ZIP + XML)
│   └── TablePrintAdapter.kt  impresión/PDF paginado
└── ui/
    ├── SplashActivity.kt    presentación inicial y créditos
    ├── MainActivity.kt      inicio, recientes, selector SAF (DBF y SQLite)
    ├── TableActivity.kt     editor DBF completo (buscar, filtro, reemplazar, deshacer)
    ├── GridAdapter.kt       filas virtualizadas del grid DBF
    ├── SqliteActivity.kt    visor/editor SQLite
    ├── MySqlActivity.kt     conexión MySQL y exportación a DBF
    ├── RecordEditor.kt      edición de un registro con validación y deshacer
    ├── SearchDialogs.kt     buscar, buscar palabra, filtro y reemplazar
    ├── Modal.kt / Notify.kt modales y avisos propios
    └── ...                  diálogos de búsqueda, filtro, campos, etc.
```

Todo el motor (`dbf/`) es Kotlin/JVM puro: se puede probar sin Android.

---

## 8. Compilar (firma incluida)

Requisitos: JDK 17+ y Android SDK (compileSdk 36).

La firma se carga desde `keystore.properties` (no se sube a git) junto con
`app/release.keystore`:

```
storeFile=release.keystore
storePassword=…
keyAlias=dbfplus
keyPassword=…
```

```bash
./gradlew :app:assembleRelease --offline
```

El APK firmado queda en `app/build/outputs/apk/release/DBFPlusUnicornio.apk`
(el nombre se fija en `build.gradle.kts`).

Para instalarlo:

```bash
adb install -r app/build/outputs/apk/release/DBFPlusUnicornio.apk
```

También se puede abrir la carpeta `DBFPlusAndroid` con Android Studio y darle Run.

---

## 9. Qué falta (siguiente fase)

- Índices `NTX` / `CDX` / `MDX` (hoy NDX).
- Informes y etiquetas.
- Importar `.xls` binario antiguo (sí se acepta `.xlsx` y CSV).
- Copia de seguridad automática antes de reescribir la estructura.
- Soporte de campos `G` (OLE) más allá de mostrarlos como memo.

---

## 10. Git: build automático y CI

El repositorio incluye un hook que compila el APK **antes de cada commit** y deja
la versión de distribución en `dist/DBFPlusUnicornio.apk`, dentro del repo. Si la
compilación falla, el commit se cancela.

Activarlo una vez por clon:

```bash
git config core.hooksPath .githooks
```

Además, GitHub Actions (`.github/workflows/build.yml`) compila en cada push a
`main` y publica una Release con el APK al crear un tag `vX.Y.Z`. Para firmar el
release en CI hay que configurar estos secrets en el repositorio:

- `ANDROID_KEYSTORE_BASE64` (keystore en base64)
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

---

© 2026 UnicornioSoftware (USC).
