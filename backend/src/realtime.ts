import { Injectable, Logger, OnModuleDestroy } from "@nestjs/common";
import { IncomingMessage, Server as HttpServer } from "node:http";
import { Socket } from "node:net";
import { WebSocket, WebSocketServer } from "ws";
import { AuthService } from "./auth.service";

@Injectable()
export class RealtimeService implements OnModuleDestroy {
  private readonly logger = new Logger(RealtimeService.name);
  private server: HttpServer | undefined;
  private websocketServer: WebSocketServer | undefined;
  private readonly onUpgrade = (request: IncomingMessage, socket: Socket, head: Buffer): void => {
    const url = new URL(request.url || "/", "http://localhost");
    if (url.pathname !== "/ws/events") return;
    const origin = request.headers.origin;
    if (origin && !/^https?:\/\/(localhost|10\.0\.2\.2)(:\d+)?$/.test(origin)) {
      socket.destroy();
      return;
    }
    this.websocketServer?.handleUpgrade(request, socket, head, (client) => {
      this.websocketServer?.emit("connection", client, request);
    });
  };
  private readonly sessionsByUser = new Map<string, Set<WebSocket>>();
  private readonly userBySocket = new WeakMap<WebSocket, string>();
  private readonly deviceBySocket = new WeakMap<WebSocket, string>();

  constructor(private readonly auth: AuthService) {}

  attach(server: HttpServer): void {
    if (this.server) return;
    this.server = server;
    this.websocketServer = new WebSocketServer({ noServer: true, maxPayload: 1024 });
    this.websocketServer.on("connection", (client: WebSocket, request: IncomingMessage) => {
      void this.accept(client, request);
    });
    server.on("upgrade", this.onUpgrade);
  }

  publishMessage(messageId: string, conversationId: string, recipientUserIds: string[]): void {
    this.publish(recipientUserIds, {
      type: "message.created",
      messageId,
      conversationId,
    });
  }

  publishAttachment(attachmentId: string, conversationId: string, recipientUserIds: string[]): void {
    this.publish(recipientUserIds, {
      type: "attachment.ready",
      attachmentId,
      conversationId,
    });
  }

  publishMessageReaction(conversationId: string, messageId: string, userIds: string[]): void {
    this.publish(userIds, { type: "message.reaction.changed", conversationId, messageId });
  }

  publishMessageRecall(conversationId: string, messageId: string, userIds: string[]): void {
    this.publish(userIds, { type: "message.recalled", conversationId, messageId });
  }

  publishDirectCall(conversationId: string, callId: string, userIds: string[], deviceIds: string[]): void {
    this.publish(userIds, { type: "call.changed", conversationId, callId }, new Set(deviceIds));
  }

  publishFriendshipChanged(affectedUserIds: string[]): void {
    this.publish(affectedUserIds, { type: "friendship.changed" });
  }

  publishGroupMembersChanged(conversationId: string, userIds: string[]): void {
    this.publish(userIds, { type: "conversation.members.changed", conversationId });
  }

  publishConversationSettingsChanged(conversationId: string, userId: string): void {
    this.publish([userId], { type: "conversation.settings.changed", conversationId });
  }

  publishProfileAvatarChanged(userId: string, affectedUserIds: string[], hasAvatar: boolean): void {
    this.publish(affectedUserIds, {
      type: "profile.avatar.changed",
      userId,
      hasAvatar: String(hasAvatar),
    });
  }

  async onModuleDestroy(): Promise<void> {
    for (const sessions of this.sessionsByUser.values()) {
      for (const session of sessions) session.close(1001, "server stopping");
    }
    this.sessionsByUser.clear();
    if (this.websocketServer) {
      await new Promise<void>((resolve) => this.websocketServer!.close(() => resolve()));
    }
    this.server?.removeListener("upgrade", this.onUpgrade);
    this.server = undefined;
  }

  private async accept(client: WebSocket, request: IncomingMessage): Promise<void> {
    const authorization = request.headers.authorization;
    if (!authorization || !authorization.startsWith("Bearer ")) {
      client.close(1008, "authentication required");
      return;
    }
    try {
      const actor = await this.auth.authenticateAccessToken(authorization.slice(7).trim());
      if (!actor) {
        client.close(1008, "authentication required");
        return;
      }
      const userSessions = this.sessionsByUser.get(actor.userId) || new Set<WebSocket>();
      userSessions.add(client);
      this.sessionsByUser.set(actor.userId, userSessions);
      this.userBySocket.set(client, actor.userId);
      this.deviceBySocket.set(client, actor.deviceId);
      client.on("close", () => this.remove(client));
      client.on("error", () => this.remove(client));
    } catch {
      client.close(1011, "temporarily unavailable");
      this.logger.warn("A realtime session could not be authenticated.");
    }
  }

  private publish(userIds: string[], event: Record<string, string>, deviceIds?: ReadonlySet<string>): void {
    const payload = JSON.stringify(event);
    for (const userId of new Set(userIds)) {
      const sessions = this.sessionsByUser.get(userId);
      if (!sessions) continue;
      for (const client of sessions) {
        if (client.readyState !== WebSocket.OPEN) continue;
        if (deviceIds && !deviceIds.has(this.deviceBySocket.get(client) ?? "")) continue;
        try {
          client.send(payload, (error) => {
            if (error) client.close(1011, "event delivery failed");
          });
        } catch {
          client.close(1011, "event delivery failed");
        }
      }
    }
  }

  private remove(client: WebSocket): void {
    const userId = this.userBySocket.get(client);
    if (!userId) return;
    const sessions = this.sessionsByUser.get(userId);
    sessions?.delete(client);
    if (sessions?.size === 0) this.sessionsByUser.delete(userId);
  }
}
