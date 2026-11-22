🦖 Dino Salto
Juego para Android inspirado en el clásico juego del dinosaurio que aparece cuando te quedás sin internet. Lo hice para mi hija: una dina con moño corre por el desierto y tiene que saltar los cactus.
Cómo se juega
Tocá en cualquier parte de la pantalla para saltar.
Esquivá los cactus: cuanto más lejos llegás, más rápido va.
El récord queda guardado en el celular.
Si salís de la app en medio de una partida, el juego queda en pausa.
Características
Personaje y gráficos dibujados por código (sin imágenes externas).
Dificultad progresiva pensada para chicos: arranca lento y las colisiones son permisivas.
Las medidas se calculan según el alto de la pantalla, así se ve igual en cualquier celular o tablet.
Pantalla completa en horizontal.
Récord guardado con `SharedPreferences`.
Tecnologías
Kotlin
Android SDK (`SurfaceView` + `Canvas` con un game loop propio en un hilo separado)
Sin dependencias externas
minSdk 26 (Android 8.0) · targetSdk 35
Estructura
```
app/src/main/java/com/matias/dinosalto/
├── MainActivity.kt   # Activity en pantalla completa
└── GameView.kt       # Lógica del juego, física, colisiones y dibujo
```
Cómo correrlo
Clonar el repositorio:
```
   git clone https://github.com/matiasalbanogonzalez-cell/JuegoDino.git
   ```
Abrir la carpeta en Android Studio y esperar el Gradle sync.
Conectar un celular con depuración USB (o usar un emulador) y apretar Run ▶.
Personalización
Al principio de `GameView.kt` están los valores para ajustar el juego:
Constante	Qué hace
`START_SPEED`	Velocidad inicial
`MAX_SPEED`	Velocidad máxima
`JUMP_VELOCITY`	Fuerza del salto
`GRAVITY`	Gravedad
Los colores están en la sección de pinturas (`dinoPaint`, `bowPaint`, `cactusPaint`, etc.) en formato `0xAARRGGBB`.
Autor
Matías González · Estudiante de desarrollo de software
