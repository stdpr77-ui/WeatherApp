# WeatherApp

Android-приложение прогноза погоды на официальных данных ICON-RU.

## Технологии

- Kotlin
- Jetpack Compose
- Android Gradle Plugin
- GitHub Actions для сборки APK

## Сборка

Откройте **Actions → Build WeatherApp APK → Run workflow**.
Готовый APK будет доступен в разделе Artifacts завершённого запуска.

## Принципы проекта

- Прогноз на 7 дней.
- Шаг прогноза — 3 часа.
- Источник метеоданных — ICON-RU и согласованные официальные источники.
- Локальный кэш прогноза; приложение и виджет используют общие данные.
- Нижняя навигация: «Графики» и «Главная».
- Метеопредупреждения и вкладка «Карты» не входят в проект.

## Текущий этап

Добавлен первый Compose-макет экранов «Главная» и «Графики».
До подключения источника на экранах отображаются прочерки, а не вымышленные погодные данные.
Добавлена адаптивная иконка приложения для экрана установки и лаунчера Android.


Build configuration updated: persistent debug signing key, functional settings/theme selection, and device location permission flow. App version 0.3.0.
