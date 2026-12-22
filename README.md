# Texture Mixer (Fabric 1.21.11)

Сборка (нужен JDK 25 и интернет; мод при этом компилируется под Java 21): `gradlew.bat build` (Windows) или `./gradlew build`.
Готовый мод: `build/libs/texturemixer-1.0.0.jar` → в `mods` вместе с Fabric API.

В игре: Настройки → Наборы ресурсов → «Миксер текстур» → выбрать текстуру → выбрать пак → «Применить».

- Паки (zip или папки) должны лежать в `resourcepacks`, включать их не обязательно.
- Выбранное попадает в `resourcepacks/texturemixer_generated` с высшим приоритетом.
- Смешиваются только PNG из `assets/*/textures` (не модели, звуки, шрифты, overlays, CIT/CTM).
