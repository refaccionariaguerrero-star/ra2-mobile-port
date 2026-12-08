# RA2 Mobile Port (Mental Omega Android)

Port nativo en **Kotlin para Android** inspirado en *Command & Conquer: Red Alert 2 / Mental Omega*, reutilizando gráficos (`.shp`, `.vxl`, `.pcx`, `.pal`), interfaz y reglas (`rulesmo.ini`) extraídos mediante herramientas propias en Python.

## Características actuales (`v0.1.0`)
- Menú principal nativo con fondo real, audio de botón y selector de facción (**Aliados** vs **Soviéticos**).
- Motor isométrico táctil en `SurfaceView` (arrastrar cámara, zoom con dos dedos, selección y órdenes de movimiento/ataque).
- Barra lateral derecha estilo Red Alert 2 (créditos, energía, mini-radar, pestañas `EDIF / DEF / INF / VEH` y cameos reales).
- 13 edificios, 6 tipos de infantería y 8 vehículos 3D voxel prerenderizados en 8 direcciones.
- Cosechadores automáticos de mineral, defensas y oleadas de IA enemiga.
- **Actualizador integrado:** botón **"BUSCAR ACTUALIZACIÓN"** en el menú principal que descarga e instala nuevos APK directamente desde **GitHub Releases**.

## Estructura
- `tools/` — Extractores en Python (`.mix`, `.pal`, `.shp`, `.vxl`, `.pcx`, `rulesmo.ini`).
- `app/` — Aplicación Android nativa en Kotlin (`minSdk 26`, `compileSdk 34`).

