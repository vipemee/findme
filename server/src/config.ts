import { z } from "zod";

/**
 * Configuration du serveur, validée au démarrage (fail fast).
 * Aucune valeur par défaut de secret : JWT_ACCESS_SECRET / JWT_REFRESH_SECRET sont obligatoires.
 */
const envSchema = z.object({
  DATABASE_URL: z.string().url(),
  PORT: z.coerce.number().int().positive().default(3000),
  JWT_ACCESS_SECRET: z.string().min(32),
  JWT_REFRESH_SECRET: z.string().min(32),
  JWT_ACCESS_TTL: z.string().default("15m"),
  JWT_REFRESH_TTL: z.string().default("30d"),
  LOCAL_AUTH_ENABLED: z.enum(["true", "false"]).default("true"),
  MURENA_SERVER: z.string().url().default("https://murena.io"),
  MAX_RETENTION_DAYS: z.coerce.number().int().min(0).default(90), // 0 = illimité
  NTFY_URL: z.string().url().default("http://localhost:8080"),
  ALLOWED_ORIGINS: z.string().default(""),
  LOG_LEVEL: z.enum(["fatal", "error", "warn", "info", "debug", "trace"]).default("info"),
});

export type Config = z.infer<typeof envSchema>;

export function loadConfig(): Config {
  const parsed = envSchema.safeParse(process.env);
  if (!parsed.success) {
    // On ne logue jamais les valeurs, seulement les clés manquantes/invalides.
    const issues = parsed.error.issues.map((i) => `${i.path.join(".")}: ${i.message}`).join("; ");
    throw new Error(`Configuration invalide: ${issues}`);
  }
  return parsed.data;
}
