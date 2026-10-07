import {
  Controller,
  Get,
  HttpCode,
  HttpStatus,
  Injectable,
  Param,
  ParseUUIDPipe,
  Post,
  Req,
  UseGuards,
} from "@nestjs/common";
import { Request } from "express";
import { randomUUID } from "node:crypto";
import { DatabaseService, SqlClient } from "./database";
import { AuthenticatedActor, badRequest, conflict, forbidden, notFound, requestActor } from "./common";
import { AuthGuard } from "./auth.service";
import { RealtimeService } from "./realtime";

interface Row extends Record<string, unknown> {
  id?: string;
  user_low_id?: string;
  user_high_id?: string;
  requested_by_user_id?: string;
  friendship_status?: string;
  [key: string]: unknown;
}

@Injectable()
export class FriendshipService {
  constructor(
    private readonly db: DatabaseService,
    private readonly realtime: RealtimeService,
  ) {}

  async request(actor: AuthenticatedActor, targetUserId: string): Promise<void> {
    if (actor.userId === targetUserId) {
      throw badRequest("SELF_FRIEND_REQUEST", "You cannot send a friend request to yourself.");
    }
    await this.db.tx(async (client) => {
      await this.lockPair(client, actor.userId, targetUserId);
      await this.requireActiveUser(client, targetUserId);
      const [low, high] = this.orderedPair(actor.userId, targetUserId);
      const found = await client.query<Row>(
        "SELECT * FROM friendships WHERE user_low_id = $1 AND user_high_id = $2 FOR UPDATE",
        [low, high],
      );
      const friendship = found.rows[0];
      if (!friendship) {
        await client.query(
          "INSERT INTO friendships (id, user_low_id, user_high_id, requested_by_user_id, friendship_status) " +
          "VALUES ($1, $2, $3, $4, 'PENDING')",
          [randomUUID(), low, high, actor.userId],
        );
        return;
      }
      if (friendship.friendship_status === "REJECTED" || friendship.friendship_status === "CANCELLED") {
        await client.query(
          "UPDATE friendships SET friendship_status = 'PENDING', requested_by_user_id = $1, updated_at = now() WHERE id = $2",
          [actor.userId, friendship.id],
        );
        return;
      }
      if (friendship.friendship_status === "BLOCKED") throw forbidden("FRIEND_REQUEST_NOT_ALLOWED");
      throw conflict("FRIENDSHIP_ALREADY_EXISTS", "A friend request or friendship already exists.");
    });
    this.realtime.publishFriendshipChanged([actor.userId, targetUserId]);
  }

  async accept(actor: AuthenticatedActor, requesterUserId: string): Promise<void> {
    await this.changeIncoming(actor, requesterUserId, "ACCEPTED");
  }

  async reject(actor: AuthenticatedActor, requesterUserId: string): Promise<void> {
    await this.changeIncoming(actor, requesterUserId, "REJECTED");
  }

  async cancel(actor: AuthenticatedActor, targetUserId: string): Promise<void> {
    await this.db.tx(async (client) => {
      await this.lockPair(client, actor.userId, targetUserId);
      const friendship = await this.findPair(client, actor.userId, targetUserId, true);
      if (friendship.friendship_status !== "PENDING" ||
          String(friendship.requested_by_user_id) !== actor.userId) {
        throw forbidden("FRIEND_REQUEST_NOT_ACTIONABLE");
      }
      await client.query(
        "UPDATE friendships SET friendship_status = 'CANCELLED', updated_at = now() WHERE id = $1",
        [friendship.id],
      );
    });
    this.realtime.publishFriendshipChanged([actor.userId, targetUserId]);
  }

  async block(actor: AuthenticatedActor, targetUserId: string): Promise<void> {
    if (actor.userId === targetUserId) throw badRequest("SELF_BLOCK", "You cannot block yourself.");
    await this.db.tx(async (client) => {
      await this.lockPair(client, actor.userId, targetUserId);
      await this.requireActiveUser(client, targetUserId);
      const [low, high] = this.orderedPair(actor.userId, targetUserId);
      const found = await client.query<Row>(
        "SELECT id FROM friendships WHERE user_low_id = $1 AND user_high_id = $2 FOR UPDATE",
        [low, high],
      );
      if (found.rows[0]) {
        await client.query(
          "UPDATE friendships SET friendship_status = 'BLOCKED', requested_by_user_id = $1, updated_at = now() WHERE id = $2",
          [actor.userId, found.rows[0].id],
        );
      } else {
        await client.query(
          "INSERT INTO friendships (id, user_low_id, user_high_id, requested_by_user_id, friendship_status) " +
          "VALUES ($1, $2, $3, $4, 'BLOCKED')",
          [randomUUID(), low, high, actor.userId],
        );
      }
    });
    this.realtime.publishFriendshipChanged([actor.userId, targetUserId]);
  }

  async listAccepted(actor: AuthenticatedActor): Promise<Array<Record<string, unknown>>> {
    return this.list(actor.userId, "ACCEPTED", false);
  }

  async listIncoming(actor: AuthenticatedActor): Promise<Array<Record<string, unknown>>> {
    return this.list(actor.userId, "PENDING", true);
  }

  private async list(
    userId: string,
    status: "ACCEPTED" | "PENDING",
    incomingOnly: boolean,
  ): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<Row>(
      "SELECT f.friendship_status, f.requested_by_user_id, " +
      "CASE WHEN f.user_low_id = $1 THEN other.id ELSE other.id END AS other_user_id, " +
      "other.handle, other.display_name " +
      "FROM friendships f JOIN user_accounts other ON other.id = " +
      "CASE WHEN f.user_low_id = $1 THEN f.user_high_id ELSE f.user_low_id END " +
      "AND other.account_status = 'ACTIVE' " +
      "WHERE (f.user_low_id = $1 OR f.user_high_id = $1) AND f.friendship_status = $2 " +
      (incomingOnly ? "AND f.requested_by_user_id <> $1 " : "") +
      "ORDER BY f.updated_at DESC",
      [userId, status],
    );
    return result.rows.map((row) => ({
      userId: row.other_user_id,
      handle: row.handle,
      displayName: row.display_name,
      status: row.friendship_status,
      incomingRequest: String(row.requested_by_user_id) !== userId,
    }));
  }

  private async changeIncoming(
    actor: AuthenticatedActor,
    requesterUserId: string,
    status: "ACCEPTED" | "REJECTED",
  ): Promise<void> {
    await this.db.tx(async (client) => {
      await this.lockPair(client, actor.userId, requesterUserId);
      const friendship = await this.findPair(client, actor.userId, requesterUserId, true);
      if (friendship.friendship_status !== "PENDING" ||
          String(friendship.requested_by_user_id) === actor.userId) {
        throw forbidden("FRIEND_REQUEST_NOT_ACTIONABLE");
      }
      await client.query(
        "UPDATE friendships SET friendship_status = $1, updated_at = now() WHERE id = $2",
        [status, friendship.id],
      );
      if (status === "ACCEPTED") {
        const [low, high] = this.orderedPair(actor.userId, requesterUserId);
        await client.query("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", ["direct:" + low + ":" + high]);
        const existing = await client.query("SELECT 1 FROM conversations WHERE direct_user_low_id = $1 AND direct_user_high_id = $2", [low, high]);
        if (!existing.rowCount) {
          const conversationId = randomUUID();
          await client.query(
            "INSERT INTO conversations (id, conversation_type, owner_user_id, direct_user_low_id, direct_user_high_id) " +
            "VALUES ($1, 'DIRECT', $2, $3, $4)",
            [conversationId, low, low, high],
          );
          await client.query(
            "INSERT INTO conversation_members (conversation_id, user_id, member_role, member_status, joined_membership_version) " +
            "VALUES ($1, $2, 'OWNER', 'ACTIVE', 1), ($1, $3, 'MEMBER', 'ACTIVE', 1)",
            [conversationId, low, high],
          );
        }
      }
    });
    this.realtime.publishFriendshipChanged([actor.userId, requesterUserId]);
  }

  private async findPair(client: SqlClient, first: string, second: string, lock = false): Promise<Row> {
    const [low, high] = this.orderedPair(first, second);
    const result = await client.query<Row>(
      "SELECT * FROM friendships WHERE user_low_id = $1 AND user_high_id = $2" +
      (lock ? " FOR UPDATE" : ""),
      [low, high],
    );
    if (!result.rows[0]) throw notFound("FRIEND_REQUEST_NOT_FOUND");
    return result.rows[0];
  }

  private async requireActiveUser(client: SqlClient, userId: string): Promise<void> {
    const result = await client.query(
      "SELECT 1 FROM user_accounts WHERE id = $1 AND account_status = 'ACTIVE'",
      [userId],
    );
    if (!result.rowCount) throw notFound("USER_NOT_FOUND");
  }

  private async lockPair(client: SqlClient, first: string, second: string): Promise<void> {
    const [low, high] = this.orderedPair(first, second);
    await client.query("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", [low + ":" + high]);
  }

  private orderedPair(first: string, second: string): [string, string] {
    return first.localeCompare(second) <= 0 ? [first, second] : [second, first];
  }
}

@Controller("v1/friends")
@UseGuards(AuthGuard)
export class FriendshipController {
  constructor(private readonly friendships: FriendshipService) {}

  @Post("requests/:userId")
  @HttpCode(HttpStatus.NO_CONTENT)
  request(
    @Req() request: Request,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<void> {
    return this.friendships.request(requestActor(request), userId.toLowerCase());
  }

  @Post("requests/:userId/accept")
  @HttpCode(HttpStatus.NO_CONTENT)
  accept(
    @Req() request: Request,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<void> {
    return this.friendships.accept(requestActor(request), userId.toLowerCase());
  }

  @Post("requests/:userId/reject")
  @HttpCode(HttpStatus.NO_CONTENT)
  reject(
    @Req() request: Request,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<void> {
    return this.friendships.reject(requestActor(request), userId.toLowerCase());
  }

  @Post("requests/:userId/cancel")
  @HttpCode(HttpStatus.NO_CONTENT)
  cancel(
    @Req() request: Request,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<void> {
    return this.friendships.cancel(requestActor(request), userId.toLowerCase());
  }

  @Post(":userId/block")
  @HttpCode(HttpStatus.NO_CONTENT)
  block(
    @Req() request: Request,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<void> {
    return this.friendships.block(requestActor(request), userId.toLowerCase());
  }

  @Get()
  list(@Req() request: Request): Promise<Array<Record<string, unknown>>> {
    return this.friendships.listAccepted(requestActor(request));
  }

  @Get("requests/incoming")
  incoming(@Req() request: Request): Promise<Array<Record<string, unknown>>> {
    return this.friendships.listIncoming(requestActor(request));
  }
}
