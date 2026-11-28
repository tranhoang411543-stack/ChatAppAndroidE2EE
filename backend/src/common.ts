import {
  ArgumentsHost,
  Catch,
  ExceptionFilter,
  CallHandler,
  ExecutionContext,
  HttpException,
  Injectable,
  NestInterceptor,
  Logger,
} from "@nestjs/common";
import { createHash, createHmac, randomBytes, timingSafeEqual } from "node:crypto";
import { Request, Response } from "express";
import { Observable, map } from "rxjs";

export class DomainError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly fieldErrors: Record<string, string> = {},
  ) {
    super(message);
    this.name = "DomainError";
  }
}

export const badRequest = (code: string, message: string) =>
  new DomainError(400, code, message);
export const unauthorized = (code = "AUTHENTICATION_REQUIRED") =>
  new DomainError(401, code, "Authentication is required.");
export const forbidden = (code: string) =>
  new DomainError(403, code, "You do not have permission for this resource.");
export const notFound = (code: string) =>
  new DomainError(404, code, "The requested resource was not found.");
export const conflict = (code: string, message: string) =>
  new DomainError(409, code, message);
export const tooManyRequests = (code: string, message: string) =>
  new DomainError(429, code, message);
export const serviceUnavailable = (code: string, message: string) =>
  new DomainError(503, code, message);

@Catch()
export class ApiExceptionFilter implements ExceptionFilter {
  private readonly logger = new Logger(ApiExceptionFilter.name);

  catch(exception: unknown, host: ArgumentsHost): void {
    const http = host.switchToHttp();
    const response = http.getResponse<Response>();
    const request = http.getRequest<Request>();
    const raw = exception as { status?: number; type?: string; message?: string };

    if (exception instanceof DomainError) {
      response.status(exception.status).json({
        code: exception.code,
        message: exception.message,
        timestamp: new Date().toISOString(),
        fieldErrors: exception.fieldErrors,
      });
      return;
    }

    if (raw && (raw.type === "entity.parse.failed" || raw.type === "encoding.unsupported")) {
      response.status(400).json({
        code: "MALFORMED_REQUEST",
        message: "The request body is malformed.",
        timestamp: new Date().toISOString(),
        fieldErrors: {},
      });
      return;
    }
    if (raw && (raw.type === "entity.too.large" || raw.status === 413)) {
      response.status(413).json({
        code: "PAYLOAD_TOO_LARGE",
        message: "The request exceeds the allowed size.",
        timestamp: new Date().toISOString(),
        fieldErrors: {},
      });
      return;
    }

    if (exception instanceof HttpException) {
      const status = exception.getStatus();
      const notFound = status === 404;
      response.status(status).json({
        code: notFound ? "NOT_FOUND" : "VALIDATION_FAILED",
        message: notFound
          ? "The requested resource was not found."
          : "The request is invalid.",
        timestamp: new Date().toISOString(),
        fieldErrors: {},
      });
      return;
    }

    const errorName = exception instanceof Error ? exception.name : "UnknownError";
    const errorMessage = exception instanceof Error ? exception.message : "Unknown exception";
    const errorStack = exception instanceof Error ? exception.stack : undefined;
    this.logger.error(
      "Unhandled API error on " + request.method + " " + request.path +
        " (" + errorName + "): " + errorMessage,
      errorStack,
    );
    response.status(500).json({
      code: "INTERNAL_ERROR",
      message: "The request could not be completed.",
      timestamp: new Date().toISOString(),
      fieldErrors: {},
    });
  }
}

@Injectable()
export class OmitNullFieldsInterceptor implements NestInterceptor {
  intercept(_context: ExecutionContext, next: CallHandler): Observable<unknown> {
    return next.handle().pipe(map((value) => omitNullFields(value)));
  }
}

function omitNullFields(value: unknown): unknown {
  if (value instanceof Date || Buffer.isBuffer(value)) return value;
  if (Array.isArray(value)) return value.map(omitNullFields);
  if (value && typeof value === "object") {
    const result: Record<string, unknown> = {};
    for (const [key, nested] of Object.entries(value)) {
      if (nested !== null && nested !== undefined) result[key] = omitNullFields(nested);
    }
    return result;
  }
  return value;
}

export const nowIso = (): string => new Date().toISOString();

export const sha256 = (value: Buffer | string): Buffer =>
  createHash("sha256").update(value).digest();

export const hashToken = (value: string): Buffer =>
  sha256(Buffer.from(value, "ascii"));

export const newOpaqueToken = (): string => randomBytes(32).toString("base64url");

export const encodeBase64Url = (value: Buffer): string => value.toString("base64url");

export const decodeBase64Url = (value: string, maxBytes: number, field: string): Buffer => {
  if (typeof value !== "string" || value.trim().length === 0 ||
      !/^[A-Za-z0-9_-]+={0,2}$/.test(value)) {
    throw badRequest("INVALID_" + field.toUpperCase(), field + " must be base64url.");
  }
  let decoded: Buffer;
  try {
    decoded = Buffer.from(value, "base64url");
  } catch {
    throw badRequest("INVALID_" + field.toUpperCase(), field + " must be base64url.");
  }
  if (decoded.length === 0 || decoded.length > maxBytes) {
    throw badRequest("INVALID_" + field.toUpperCase(), field + " has an invalid size.");
  }
  return decoded;
};

export const decodeExact = (value: string, expected: number, field: string): Buffer => {
  const decoded = decodeBase64Url(value, expected, field);
  if (decoded.length !== expected) {
    throw badRequest("INVALID_" + field.toUpperCase(), field + " has an invalid size.");
  }
  return decoded;
};

export const constantTimeEqual = (first: Buffer, second: Buffer): boolean =>
  first.length === second.length && timingSafeEqual(first, second);

export const hmacSha256 = (key: Buffer, message: Buffer): Buffer =>
  createHmac("sha256", key).update(message).digest();

export const requestActor = (request: Request): AuthenticatedActor => {
  const actor = (request as Request & { actor?: AuthenticatedActor }).actor;
  if (!actor) {
    throw unauthorized();
  }
  return actor;
};

export interface AuthenticatedActor {
  sessionId: string;
  userId: string;
  deviceId: string;
  switchRequestId?: string;
  switchStatus?: string;
}

export const uniqueStrings = (values: string[]): Set<string> => new Set(values);

export const assertBufferBody = (body: unknown, maxBytes: number, code: string): Buffer => {
  if (!Buffer.isBuffer(body) || body.length === 0) {
    throw badRequest("MALFORMED_REQUEST", "The request body is malformed.");
  }
  if (body.length > maxBytes) {
    throw new DomainError(413, code, "The request exceeds the allowed size.");
  }
  return body;
};

export const isUuid = (value: string): boolean =>
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(value);

export const parsePageAfter = (value: string | undefined): number => {
  if (value === undefined || value === "") return 0;
  if (!/^\d+$/.test(value)) throw badRequest("VALIDATION_FAILED", "The request is invalid.");
  const parsed = Number(value);
  if (!Number.isSafeInteger(parsed) || parsed < 0) {
    throw badRequest("VALIDATION_FAILED", "The request is invalid.");
  }
  return parsed;
};

export const mapPostgresConflict = (error: unknown): never => {
  const pgError = error as { code?: string; constraint?: string };
  if (pgError?.code === "23505") {
    const constraint = pgError.constraint ?? "";
    const message = constraint.includes("email")
      ? "This email or phone is already in use."
      : constraint.includes("handle")
        ? "This username is unavailable."
        : "This resource already exists.";
    throw conflict("RESOURCE_ALREADY_EXISTS", message);
  }
  throw error;
};
