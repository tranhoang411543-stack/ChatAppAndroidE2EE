import "reflect-metadata";
import { NestFactory } from "@nestjs/core";
import { ValidationPipe } from "@nestjs/common";
import { json, raw } from "express";
import type { CustomOrigin } from "@nestjs/common/interfaces/external/cors-options.interface";
import { resolve } from "node:path";
import * as dotenv from "dotenv";
import { AppModule } from "./app.module";
import { ApiExceptionFilter, DomainError, OmitNullFieldsInterceptor } from "./common";
import { RealtimeService } from "./realtime";

dotenv.config({ path: resolve(__dirname, "..", ".env") });

function validateStartupConfiguration(): void {
  const profile = process.env.CHATAPP_PROFILE ||
    (process.env.NODE_ENV === "production" ? "production" : "local");
  const pepper = process.env.CHATAPP_VERIFICATION_CODE_PEPPER;
  if ((!pepper || pepper.trim().length === 0) && profile !== "local") {
    throw new Error("CHATAPP_VERIFICATION_CODE_PEPPER is required outside the local profile.");
  }
  const totpEncryptionKey = process.env.CHATAPP_TOTP_ENCRYPTION_KEY;
  if ((!totpEncryptionKey || !/^[A-Za-z0-9_-]{43}$/.test(totpEncryptionKey)) && profile !== "local") {
    throw new Error("CHATAPP_TOTP_ENCRYPTION_KEY must be a 32-byte base64url value outside the local profile.");
  }
  if (process.env.NODE_ENV === "production") {
    if (profile === "local") throw new Error("CHATAPP_PROFILE must not be local in production.");
    for (const name of ["CHATAPP_SMTP_USERNAME", "CHATAPP_SMTP_PASSWORD", "CHATAPP_DB_PASSWORD"]) {
      if (!process.env[name]) throw new Error(name + " must be configured in production.");
    }
  }
  const port = Number(process.env.CHATAPP_PORT || 8080);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error("CHATAPP_PORT must be a valid TCP port.");
  }
}

async function bootstrap(): Promise<void> {
  validateStartupConfiguration();
  const app = await NestFactory.create(AppModule, { bodyParser: false });
  app.use("/v1/me/avatar", raw({ type: "image/jpeg", limit: "512kb" }));
  app.use("/v1/attachments", raw({ type: "application/octet-stream", limit: "1mb" }));
  app.use(json({ limit: "600kb" }));
  const allowNativeAndLocalOrigin: CustomOrigin = (origin, callback) => {
      if (!origin || /^https?:\/\/(localhost|10\.0\.2\.2)(:\d+)?$/.test(origin)) {
        callback(null, true);
      } else {
        callback(null, false);
      }
  };
  app.enableCors({
    origin: allowNativeAndLocalOrigin,
    allowedHeaders: ["Authorization", "Content-Type", "X-Chunk-Sha256"],
    methods: ["GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"],
  });
  app.useGlobalPipes(new ValidationPipe({
    transform: true,
    whitelist: true,
    forbidNonWhitelisted: false,
    exceptionFactory: (errors) => {
      if (errors.some((error) => error.property === "keyId" && error.value == null)) {
        return new DomainError(400, "CHAT_UPDATE_REQUIRED", "Hãy cập nhật ứng dụng để sử dụng giao thức chat hiện tại.");
      }
      const fields: Record<string, string> = {};
      for (const error of errors) {
        const constraints = error.constraints ? Object.values(error.constraints) : [];
        if (constraints.length) fields[error.property] = constraints[0];
      }
      return new DomainError(400, "VALIDATION_FAILED", "Please correct the invalid fields.", fields);
    },
  }));
  app.useGlobalFilters(new ApiExceptionFilter());
  app.useGlobalInterceptors(new OmitNullFieldsInterceptor());
  app.enableShutdownHooks();
  const port = Number(process.env.CHATAPP_PORT || 8080);
  await app.listen(port, "0.0.0.0");
  app.get(RealtimeService).attach(app.getHttpServer());
  console.log("ChatApp NestJS API listening on port " + port + ".");
}

void bootstrap();
